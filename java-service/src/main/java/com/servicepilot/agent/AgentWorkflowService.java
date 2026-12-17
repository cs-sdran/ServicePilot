package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.BusinessTime;
import com.servicepilot.agent.AgentTaskMapper.Task;
import com.servicepilot.agent.AgentTaskService.Rejected;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.order.OrderQueryService;
import com.servicepilot.repair.RepairDeviceMapper;
import com.servicepilot.repair.RepairTicketMapper;
import com.servicepilot.repair.RepairTicketService;
import com.servicepilot.warranty.WarrantyController.WarrantyResponse;
import com.servicepilot.warranty.WarrantyQueryService;
import com.servicepilot.web.BusinessResourceId;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & agent-http")
class AgentWorkflowService {
    private static final String DRAFT_OP = "AGENT_REPAIR_DRAFT";
    private static final String DECISION_OP = "AGENT_REPAIR_DECISION";
    private static final String INPUT_OP = "AGENT_TASK_INPUT";
    private static final String TICKET_OP = "AGENT_REPAIR_TICKET";
    private final AgentTaskService auth;
    private final AgentTaskMapper tasks;
    private final AgentWorkflowMapper workflow;
    private final OrderQueryService orders;
    private final WarrantyQueryService warranty;
    private final RepairDeviceMapper devices;
    private final RepairTicketMapper tickets;
    private final RefundMapper refunds;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;

    AgentWorkflowService(AgentTaskService auth, AgentTaskMapper tasks, AgentWorkflowMapper workflow, OrderQueryService orders,
                         WarrantyQueryService warranty, RepairDeviceMapper devices, RepairTicketMapper tickets, RefundMapper refunds,
                         IdempotencyStore idempotency, ObjectMapper json) {
        this.auth = auth;
        this.tasks = tasks;
        this.workflow = workflow;
        this.orders = orders;
        this.warranty = warranty;
        this.devices = devices;
        this.tickets = tickets;
        this.refunds = refunds;
        this.idempotency = idempotency;
        this.json = json;
    }

    @Transactional
    public JsonNode warranty(Jwt worker, String taskId, String traceId, String orderNo, String itemId) {
        workerScope(worker);
        auth.workerTask(worker, taskId, traceId);
        var task = tasks.lockTask(taskId);
        auth.authorizeWorker(worker, taskId, traceId);
        var item = id(itemId);
        var previous = workflow.assessment(taskId);
        if (previous != null) {
            if (!previous.orderNo().equals(orderNo) || !previous.itemId().equals(item)) {
                throw conflict("WARRANTY_ITEM_MISMATCH", "本任务已查询其他订单项");
            }
            return parse(previous.assessmentJson());
        }
        var result = WarrantyResponse.from(warranty.findForCustomer(orderNo, item, task.customerId(),
                LocalDate.now(BusinessTime.SHANGHAI)).orElseThrow(AgentTaskService::notFound));
        JsonNode snapshot = json.valueToTree(result);
        workflow.saveAssessment(taskId, orderNo, item, snapshot.toString());
        return snapshot;
    }

    JsonNode savedAssessment(String taskId, String orderNo, String itemId) {
        var snapshot = workflow.assessment(taskId);
        AgentEvent.require(snapshot != null && snapshot.orderNo().equals(orderNo) && snapshot.itemId().equals(id(itemId)));
        return parse(snapshot.assessmentJson());
    }

    @Transactional
    public Write draft(Jwt worker, String taskId, String traceId, String key, JsonNode body) {
        workerScope(worker);
        auth.workerTask(worker, taskId, traceId);
        var task = tasks.lockTask(taskId);
        auth.authorizeWorker(worker, taskId, traceId);
        exactFields(body, "orderNo", "orderItemId", "deviceInstanceId", "faultSummary", "recommendation");
        String orderNo = text(body, "orderNo", 32);
        var itemId = id(text(body, "orderItemId", 20));
        var deviceId = id(text(body, "deviceInstanceId", 20));
        String fault = text(body, "faultSummary", 1000);
        String recommendation = text(body, "recommendation", 2000);
        byte[] digest = digest(orderNo, itemId.toString(), deviceId.toString(), fault, recommendation);
        var replay = replay(task.id(), DRAFT_OP, key, digest);
        if (replay != null) {
            return replay;
        }

        var device = devices.findForCustomerForShare(orderNo, itemId, deviceId, task.customerId())
                .orElseThrow(AgentTaskService::notFound);
        serviceable(device);
        var item = orderItem(task, orderNo, itemId.toString());
        var product = json.valueToTree(Map.of("productId", item.productId(), "productName", item.productName(), "model", item.model()));
        var expires = now().plusMinutes(30);
        var draft = new AgentWorkflowMapper.Draft(UUID.randomUUID().toString(), task.id(), orderNo, itemId, deviceId,
                workflow.nextVersion(task.id()), product.toString(), device.serialNumber(), fault, recommendation, "PENDING", null, expires);
        workflow.insertDraft(draft, digest);
        return save(task.id(), DRAFT_OP, key, digest, 201, draftSnapshot(draft));
    }

    @Transactional
    public Write submitInput(Jwt customer, String taskId, String key, JsonNode body) {
        exactFields(body, "waitId", "input");
        var actor = lockActor(customer);
        var task = customerTask(customer, taskId);
        String waitId = AgentTaskService.uuid(text(body, "waitId", 36));
        var supplied = body.path("input");
        if (!supplied.isObject()) {
            throw new IllegalArgumentException("input must be an object");
        }
        var normalized = new java.util.TreeMap<String, String>();
        supplied.fields().forEachRemaining(field -> {
            if (!field.getValue().isTextual()) {
                throw new IllegalArgumentException("Input values must be text");
            }
            normalized.put(field.getKey(), field.getValue().textValue().strip());
        });
        byte[] digest = digest(task.id(), waitId, json.valueToTree(normalized).toString());
        String scope = "user:" + actor;
        var replay = replay(scope, INPUT_OP, key, digest);
        if (replay != null) {
            return replay;
        }
        requireWait(task, waitId);
        var expected = waitData(task).path("data");
        var input = json.createObjectNode();
        switch (task.waitKind()) {
            case "ORDER_INFO" -> {
                var required = new TreeSet<String>();
                expected.path("requiredFields").forEach(field -> required.add(field.asText()));
                exactFields(supplied, required.toArray(String[]::new));
                String orderNo = required.contains("orderNo") ? text(supplied, "orderNo", 32) : expected.path("orderNo").asText();
                var order = orders.findForCustomer(orderNo, task.customerId()).orElseThrow(AgentTaskService::notFound);
                input.put("orderNo", order.orderNo());
                if (required.contains("orderItemId")) {
                    var item = orderItem(task, orderNo, id(text(supplied, "orderItemId", 20)).toString());
                    input.put("orderItemId", item.orderItemId());
                }
            }
            case "REPAIR_DEVICE" -> {
                exactFields(supplied, "deviceInstanceId");
                var deviceId = id(text(supplied, "deviceInstanceId", 20));
                var device = devices.findForCustomer(expected.path("orderNo").asText(),
                        id(expected.path("orderItemId").asText()), deviceId, task.customerId())
                        .orElseThrow(AgentTaskService::notFound);
                input.put("deviceInstanceId", device.deviceInstanceId().toString());
            }
            case "FAULT_DETAILS" -> {
                exactFields(supplied, "faultDescription");
                input.put("faultDescription", text(supplied, "faultDescription", 1000));
            }
            case "REFUND_REASON" -> {
                exactFields(supplied, "reason");
                String orderNo = expected.path("orderNo").asText();
                var item = orderItem(task, orderNo, expected.path("orderItemId").asText());
                input.put("orderNo", orderNo).put("orderItemId", item.orderItemId())
                        .put("reason", text(supplied, "reason", 1000));
            }
            default -> throw conflict("TASK_WAIT_MISMATCH", "当前等待需要单独的维修确认入口");
        }
        String inputId = queueResume(task, actor, task.waitKind(), input);
        return save(scope, INPUT_OP, key, digest, 202, json.valueToTree(Map.of("inputId", inputId, "waitId", waitId)));
    }

    @Transactional
    public Write decide(Jwt customer, String confirmationId, String key, JsonNode body) {
        boolean withNote = body.has("changeNote");
        exactFields(body, withNote ? new String[]{"draftVersion", "decision", "changeNote"} : new String[]{"draftVersion", "decision"});
        int version = version(body);
        String decision = text(body, "decision", 20);
        String note = withNote ? text(body, "changeNote", 1000) : "";
        if (withNote && !decision.equals("REQUEST_CHANGES")) {
            throw new IllegalArgumentException("changeNote requires REQUEST_CHANGES");
        }
        String next = switch (decision) {
            case "CONFIRMED", "DECLINED" -> decision;
            case "REQUEST_CHANGES" -> "SUPERSEDED";
            default -> throw new IllegalArgumentException("Unknown decision");
        };
        var actor = lockActor(customer);
        var initial = knownDraft(AgentTaskService.uuid(confirmationId));
        var task = customerTask(customer, initial.taskId());
        var draft = knownDraft(confirmationId);
        byte[] digest = digest(confirmationId, Integer.toString(version), decision, note);
        String scope = "user:" + actor;
        var replay = replay(scope, DECISION_OP, key, digest);
        if (replay != null) {
            return replay;
        }
        if (version != draft.version() || !confirmationId.equals(task.waitRef()) || !"REPAIR_CONFIRMATION".equals(task.waitKind())
                || !"PENDING".equals(draft.status())) {
            throw conflict("REPAIR_DRAFT_VERSION_MISMATCH", "请查看当前待确认草稿");
        }
        requireWait(task, task.waitId());
        if (decision.equals("CONFIRMED")) {
            requireFresh(draft);
        }
        workflow.decide(confirmationId, next, actor);
        var input = json.createObjectNode().put("decision", decision).put("confirmationId", confirmationId).put("draftVersion", version);
        if (withNote) {
            input.put("changeNote", note);
        }
        String inputId = queueResume(task, actor, "REPAIR_CONFIRMATION", input);
        return save(scope, DECISION_OP, key, digest, 202, json.valueToTree(Map.of(
                "confirmationId", confirmationId, "status", next, "inputId", inputId)));
    }

    @Transactional
    public Write ticket(Jwt worker, String taskId, String traceId, String key, JsonNode body) {
        workerScope(worker);
        auth.workerTask(worker, taskId, traceId);
        var task = tasks.lockTask(taskId);
        exactFields(body, "confirmationId", "draftVersion");
        String confirmationId = AgentTaskService.uuid(text(body, "confirmationId", 36));
        int version = version(body);
        var draft = knownDraft(confirmationId);
        if (!draft.taskId().equals(task.id())) {
            throw AgentTaskService.notFound();
        }
        if (version != draft.version()) {
            throw conflict("REPAIR_DRAFT_VERSION_MISMATCH", "草稿版本不匹配");
        }
        byte[] digest = digest(confirmationId, Integer.toString(version));
        var replay = replay(taskId, TICKET_OP, key, digest);
        if (replay != null) {
            return replay;
        }
        var existing = workflow.createdTicket(confirmationId);
        if (existing != null) {
            return save(task.id(), TICKET_OP, key, digest, 200, ticketJson(existing));
        }
        if (!"CONFIRMED".equals(draft.status()) || draft.decidedBy() == null
                || !confirmationId.equals(task.waitRef()) || !"WAITING_CUSTOMER".equals(task.status())
                || workflow.hasInput(task.id(), task.waitId()) != 1) {
            throw conflict("REPAIR_CONFIRMATION_REQUIRED", "需要客户确认当前草稿");
        }
        auth.authorizeWorker(worker, taskId, traceId);
        requireFresh(draft);
        var device = devices.findForCustomerForShare(draft.orderNo(), draft.orderItemId(), draft.deviceId(), task.customerId())
                .orElseThrow(AgentTaskService::notFound);
        serviceable(device);
        if (!device.serialNumber().equals(draft.serialNumber())) {
            throw conflict("REPAIR_DEVICE_MISMATCH", "设备标识已变化，请重新确认");
        }
        String number = RepairTicketService.newTicketNumber();
        LocalDateTime createdAt = now();
        tickets.insertTicket(number, draft.orderItemId(), draft.deviceId(), draft.fault(), draft.recommendation(), createdAt);
        var ticketId = tickets.findTicketId(number);
        workflow.attachConfirmation(ticketId, confirmationId);
        workflow.insertTicketAction(ticketId, draft.decidedBy(), task.id(), createdAt);
        return save(task.id(), TICKET_OP, key, digest, 201,
                ticketJson(new AgentWorkflowMapper.CreatedTicket(ticketId, number, draft.deviceId(), "OPEN", createdAt)));
    }

    JsonNode verifyTicket(Jwt worker, String taskId, String traceId, String ticketNo) {
        activeWorker(worker, taskId, traceId);
        var ticket = workflow.ticketForTask(taskId, ticketNo);
        if (ticket == null) {
            throw AgentTaskService.notFound();
        }
        return ticketJson(ticket);
    }

    JsonNode fetchInput(Jwt worker, String taskId, String traceId, String inputId) {
        var task = activeWorker(worker, taskId, traceId);
        var history = json.createArrayNode();
        for (var input : workflow.history(task.id())) {
            var data = parse(input.inputJson());
            history.addObject().put("inputKind", input.inputKind()).set("input", data);
            if (input.id().equals(inputId) && input.waitId().equals(task.waitId())) {
                var result = json.createObjectNode().put("inputId", inputId).put("waitId", input.waitId())
                        .put("inputKind", input.inputKind()).put("submittedAt", input.createdAt().toInstant(ZoneOffset.UTC).toString());
                result.set("input", data);
                result.set("history", history);
                return result;
            }
        }
        throw AgentTaskService.notFound();
    }

    @Transactional(readOnly = true)
    public AgentTaskService.TaskView view(Jwt customer, String id) {
        var result = auth.view(customer, id);
        JsonNode wait = null;
        if ("WAITING_CUSTOMER".equals(result.status())) {
            wait = displayWait(id, new BigInteger(customer.getSubject()));
        } else if ("WAITING_APPROVAL".equals(result.status())) {
            var application = refunds.byTask(id);
            var waiting = json.createObjectNode().put("waitId", application.waitId()).put("kind", "REFUND_APPROVAL")
                    .put("ref", application.id().toString()).put("prompt", "退款申请已提交，等待主管审批结果");
            waiting.putObject("data").put("applicationId", application.id().toString())
                    .put("applicationNo", application.applicationNo()).put("status", application.status());
            wait = waiting;
        }
        var details = "NEEDS_REVIEW".equals(result.status()) ? reviewDetails(id, result.result()) : result.result();
        return new AgentTaskService.TaskView(result.taskId(), result.traceId(), result.status(), result.lastEventSeq(),
                details, result.reasonCode(), wait, result.reviewRequired());
    }

    private JsonNode reviewDetails(String taskId, JsonNode summary) {
        ObjectNode result = summary.deepCopy();
        var task = tasks.findTask(taskId);
        if ("REPAIR".equals(task.intent())) {
            var ticket = workflow.ticketForReview(taskId);
            if (ticket != null) {
                result.putObject("refs").put("ticketNo", ticket.ticketNo()).put("ticketStatus", ticket.status());
            }
        } else if ("REFUND".equals(task.intent())) {
            var application = refunds.byTask(taskId);
            if (application != null) {
                result.putObject("refs").put("applicationId", application.id().toString())
                        .put("applicationNo", application.applicationNo()).put("refundStatus", application.status());
            }
        }
        return result;
    }

    private JsonNode displayWait(String id, BigInteger customer) {
        var task = tasks.findTask(id);
        if (task == null || !task.customerId().equals(customer) || !"WAITING_CUSTOMER".equals(task.status())) {
            return null;
        }
        var wait = waitData(task).deepCopy();
        if (!(wait instanceof ObjectNode view)) {
            throw new IllegalStateException("Invalid stored waiting event");
        }
        var data = view.withObject("/data");
        if (task.waitKind().equals("REPAIR_CONFIRMATION")) {
            view.set("data", draftSnapshot(knownDraft(task.waitRef())));
        } else if (task.waitKind().equals("REPAIR_DEVICE")) {
            var item = orderItem(task, data.path("orderNo").asText(), data.path("orderItemId").asText());
            data.set("devices", json.valueToTree(item.devices()));
        } else if (task.waitKind().equals("ORDER_INFO") && data.has("orderNo")) {
            var order = orders.findForCustomer(data.path("orderNo").asText(), task.customerId()).orElseThrow(AgentTaskService::notFound);
            data.set("items", json.valueToTree(order.items().stream().map(item -> Map.of(
                    "orderItemId", item.orderItemId(), "productName", item.productName(), "model", item.model())).toList()));
        }
        return view;
    }

    OrderQueryService.OrderItem orderItem(Task task, String orderNo, String itemId) {
        return orders.findForCustomer(orderNo, task.customerId()).stream().flatMap(order -> order.items().stream())
                .filter(item -> item.orderItemId().equals(itemId)).findFirst().orElseThrow(AgentTaskService::notFound);
    }

    private JsonNode draftSnapshot(AgentWorkflowMapper.Draft draft) {
        var result = json.createObjectNode().put("confirmationId", draft.id()).put("draftVersion", draft.version())
                .put("orderItemId", draft.orderItemId().toString()).put("faultSummary", draft.fault())
                .put("recommendation", draft.recommendation()).put("status", draft.status())
                .put("expiresAt", draft.expiresAt().toInstant(ZoneOffset.UTC).toString());
        result.set("product", parse(draft.productJson()));
        result.putObject("device").put("deviceInstanceId", draft.deviceId().toString()).put("serialNumber", draft.serialNumber());
        return result;
    }

    private static RepairTicketService.Ticket ticketView(AgentWorkflowMapper.CreatedTicket ticket) {
        return new RepairTicketService.Ticket(ticket.id().toString(), ticket.ticketNo(), ticket.deviceId().toString(),
                ticket.status(), ticket.createdAt().toInstant(ZoneOffset.UTC));
    }

    private JsonNode ticketJson(AgentWorkflowMapper.CreatedTicket ticket) {
        return json.valueToTree(ticketView(ticket));
    }

    private String queueResume(Task task, BigInteger actor, String kind, JsonNode input) {
        String inputId = UUID.randomUUID().toString();
        workflow.insertInput(inputId, task.id(), task.waitId(), task.lastEventSeq(), actor, kind, input.toString());
        String payload = json.createObjectNode().put("waitId", task.waitId()).put("reason", "CUSTOMER_INPUT")
                .put("refId", inputId).toString();
        tasks.insertResume(UUID.randomUUID().toString(), task.id(), auth.resumeTraceparent(task), payload, task.waitId());
        return inputId;
    }

    private JsonNode waitData(Task task) {
        return parse(tasks.eventPayload(task.id(), task.lastEventSeq())).path("data");
    }

    private BigInteger lockActor(Jwt jwt) {
        var actor = AgentTaskService.actor(jwt);
        if (tasks.lockCustomerActor(actor, new BigInteger(jwt.getSubject())) == null) {
            throw AgentTaskService.forbidden();
        }
        return actor;
    }

    private Task customerTask(Jwt customer, String taskId) {
        var task = tasks.lockTask(AgentTaskService.uuid(taskId));
        if (task == null || !task.customerId().toString().equals(customer.getSubject())) {
            throw AgentTaskService.notFound();
        }
        return task;
    }

    private void requireWait(Task task, String waitId) {
        if (!"WAITING_CUSTOMER".equals(task.status()) || !waitId.equals(task.waitId()) || workflow.hasInput(task.id(), waitId) != 0) {
            throw conflict("TASK_WAIT_MISMATCH", "当前等待已经改变或已提交");
        }
    }

    private Task activeWorker(Jwt worker, String taskId, String traceId) {
        workerScope(worker);
        return auth.authorizeWorker(worker, taskId, traceId);
    }

    static void workerScope(Jwt worker) {
        if (!(worker.getClaims().get("scope") instanceof String scope)
                || !Arrays.asList(scope.split(" ")).contains("agent:workflow:execute")) {
            throw AgentTaskService.forbidden();
        }
    }

    private AgentWorkflowMapper.Draft knownDraft(String id) {
        var draft = workflow.draft(id);
        if (draft == null) {
            throw AgentTaskService.notFound();
        }
        return draft;
    }

    private static void requireFresh(AgentWorkflowMapper.Draft draft) {
        if (!now().isBefore(draft.expiresAt())) {
            throw conflict("REPAIR_CONFIRMATION_EXPIRED", "草稿已过期，请重新确认");
        }
    }

    private static void serviceable(RepairDeviceMapper.Device device) {
        if (!"SIGNED".equals(device.orderItemStatus())) {
            throw new Rejected(422, "ORDER_ITEM_NOT_SERVICEABLE", "订单项当前不可申请维修");
        }
    }

    byte[] digest(String... values) {
        var array = json.createArrayNode();
        Arrays.stream(values).forEach(array::add);
        return IdempotencyStore.digest(array);
    }

    Write replay(String scope, String operation, String key, byte[] digest) {
        return idempotency.findReplay(scope, operation, key, digest, WriteSnapshot.class,
                () -> conflict("IDEMPOTENCY_CONFLICT", "幂等键已用于其他内容"))
                .map(previous -> new Write(previous.status(), previous.body(), true)).orElse(null);
    }

    Write save(String scope, String operation, String key, byte[] digest, int status, JsonNode body) {
        idempotency.save(scope, operation, key, digest, status, new WriteSnapshot(status, body), now());
        return new Write(status, body, false);
    }

    JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid persisted workflow JSON", invalid);
        }
    }

    static BigInteger id(String value) {
        return BusinessResourceId.parse(value).orElseThrow(() -> new IllegalArgumentException("Invalid business ID"));
    }

    private static int version(JsonNode body) {
        JsonNode value = body.path("draftVersion");
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
            throw new IllegalArgumentException("Invalid draft version");
        }
        return value.intValue();
    }

    static void exactFields(JsonNode body, String... fields) {
        if (!body.isObject() || body.size() != fields.length || !Arrays.stream(fields).allMatch(body::has)) {
            throw new IllegalArgumentException("Invalid request fields");
        }
    }

    static String text(JsonNode node, String field, int max) {
        String value = AgentEvent.text(node, field).strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > max) {
            throw new IllegalArgumentException("Invalid text length");
        }
        return value;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private static Rejected conflict(String code, String message) {
        return new Rejected(409, code, message);
    }

    record WriteSnapshot(int status, JsonNode body) {}
    record Write(int status, JsonNode body, boolean replayed) {}
}
