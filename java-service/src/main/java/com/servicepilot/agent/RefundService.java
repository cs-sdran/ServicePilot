package com.servicepilot.agent;

import static com.servicepilot.agent.AgentWorkflowService.exactFields;
import static com.servicepilot.agent.AgentWorkflowService.id;
import static com.servicepilot.agent.AgentWorkflowService.text;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.BusinessTime;
import com.servicepilot.agent.AgentTaskService.Rejected;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & agent-http & refund-http")
class RefundService {
    static final String SUPERVISOR_AUDIENCE = "servicepilot-supervisor";
    static final String APPROVE_SCOPE = "refund:approve";
    private static final String CREATE = "AGENT_REFUND_CREATE";
    private static final String DECIDE = "REFUND_DECISION";

    private final RefundMapper refunds;
    private final AgentTaskMapper tasks;
    private final AgentTaskService auth;
    private final AgentWorkflowService workflow;
    private final ObjectMapper json;

    RefundService(RefundMapper refunds, AgentTaskMapper tasks, AgentTaskService auth,
                  AgentWorkflowService workflow, ObjectMapper json) {
        this.refunds = refunds;
        this.tasks = tasks;
        this.auth = auth;
        this.workflow = workflow;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentWorkflowService.Write submit(Jwt worker, String taskId, String traceId, String key, JsonNode body) {
        AgentWorkflowService.workerScope(worker);
        auth.workerTask(worker, taskId, traceId);
        var task = tasks.lockTask(taskId);
        exactFields(body, "orderNo", "orderItemId", "reason", "waitId");
        var orderNo = text(body, "orderNo", 32);
        var itemId = id(text(body, "orderItemId", 20));
        var reason = text(body, "reason", 1000);
        var waitId = AgentTaskService.uuid(text(body, "waitId", 36));
        var digest = workflow.digest(orderNo, itemId.toString(), reason, waitId);
        var replay = workflow.replay(taskId, CREATE, key, digest);
        if (replay != null) {
            return replay;
        }
        auth.authorizeWorker(worker, taskId, traceId);
        if (!"REFUND".equals(task.intent()) || !"WAITING_CUSTOMER".equals(task.status())
                || !"REFUND_REASON".equals(task.waitKind()) || waitId.equals(task.waitId())) {
            throw new Rejected(409, "TASK_WAIT_MISMATCH", "当前任务尚未收到退款理由");
        }
        var persisted = refunds.refundInput(taskId, task.waitId());
        if (persisted == null) {
            throw new Rejected(409, "TASK_WAIT_MISMATCH", "当前任务尚未收到退款理由");
        }
        var input = workflow.parse(persisted);
        if (!orderNo.equals(input.path("orderNo").asText()) || !itemId.toString().equals(input.path("orderItemId").asText())
                || !reason.equals(input.path("reason").asText())) {
            throw new Rejected(409, "TASK_WAIT_MISMATCH", "退款申请与客户提交的信息不一致");
        }
        var item = refunds.lockItem(itemId, orderNo, task.customerId());
        if (item == null) {
            throw AgentTaskService.notFound();
        }
        var blocking = refunds.blocking(itemId);
        if (blocking != null) {
            throw existing(blocking);
        }
        var prior = refunds.byTask(taskId);
        if (prior != null) {
            throw new Rejected(409, "REFUND_ALREADY_EXISTS", "该任务已有退款申请", reference(prior));
        }

        var evaluated = Instant.now();
        var delivered = deliveredAt(item, evaluated);
        var policies = refunds.activePolicies(item.productId(), evaluated.atZone(BusinessTime.SHANGHAI).toLocalDate());
        if (policies.size() != 1) {
            throw policyError(policies.isEmpty() ? "POLICY_MISSING" : "POLICY_AMBIGUOUS");
        }
        var policy = policies.getFirst();
        var until = eligibleUntil(delivered, evaluated, policy.windowDays());
        var snapshot = json.createObjectNode()
                .put("deliveredAt", businessTime(delivered)).put("eligibleUntil", businessTime(until))
                .put("evaluatedAt", businessTime(evaluated.truncatedTo(ChronoUnit.MICROS)))
                .put("zone", BusinessTime.SHANGHAI.getId()).put("windowDays", policy.windowDays())
                .put("policyCode", policy.policyCode()).put("version", policy.version()).put("sourceRef", policy.sourceRef());
        var number = "REF-" + UUID.randomUUID().toString().replace("-", "").substring(0, 28).toUpperCase(Locale.ROOT);
        refunds.insert(number, item, taskId, waitId, policy.id(), snapshot.toString(), reason, utc(evaluated));
        return workflow.save(taskId, CREATE, key, digest, 201, detail(refunds.byTask(taskId), null, true));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentWorkflowService.Write decide(Jwt supervisor, String applicationId, String key, JsonNode body) {
        var actor = requireSupervisor(supervisor, true);
        exactFields(body, "decision", "reason");
        String decision = text(body, "decision", 16);
        if (!Set.of("APPROVED", "REJECTED").contains(decision)) {
            throw new IllegalArgumentException("Invalid decision");
        }
        var reason = text(body, "reason", 1000);
        var initial = find(id(applicationId));
        var task = tasks.lockTask(initial.taskId());
        refunds.lockItemById(initial.itemId());
        var application = refunds.lockApplication(initial.id());
        var digest = workflow.digest(applicationId, decision, reason);
        String scope = "user:" + actor;
        var replay = workflow.replay(scope, DECIDE, key, digest);
        if (replay != null) {
            return replay;
        }
        if (!"PENDING_APPROVAL".equals(application.status())) {
            throw new Rejected(409, "APPROVAL_ALREADY_DECIDED", "申请已经审批", reference(application));
        }
        var now = utc(Instant.now());
        refunds.insertApproval(application.id(), actor, decision, reason, now);
        if (refunds.decide(application.id(), decision, now) != 1) {
            throw new IllegalStateException("Approval did not update its application");
        }
        if (!"NEEDS_REVIEW".equals(task.status())) {
            var resume = json.createObjectNode().put("waitId", application.waitId()).put("reason", "REFUND_DECISION")
                    .put("refId", application.id().toString());
            tasks.insertResume(UUID.randomUUID().toString(), task.id(), auth.resumeTraceparent(task),
                    resume.toString(), application.waitId());
        }
        var response = json.createObjectNode().put("applicationId", applicationId).put("status", decision);
        response.set("approval", approvalJson(new RefundMapper.Approval(actor, decision, reason, now), false));
        return workflow.save(scope, DECIDE, key, digest, 201, response);
    }

    @Transactional(readOnly = true)
    public JsonNode workerDetail(Jwt worker, String taskId, String traceId, String applicationId) {
        AgentWorkflowService.workerScope(worker);
        var task = auth.authorizeWorker(worker, taskId, traceId);
        var application = find(id(applicationId));
        if (!task.id().equals(application.taskId())) {
            throw AgentTaskService.notFound();
        }
        return detail(application, refunds.approval(application.id()), false);
    }

    @Transactional(readOnly = true)
    public JsonNode publicDetail(Jwt viewer, String applicationId) {
        boolean supervisor = viewer.getAudience().contains(SUPERVISOR_AUDIENCE);
        if (supervisor) {
            requireSupervisor(viewer, false);
        }
        var application = find(id(applicationId));
        if (!supervisor && !application.customerId().toString().equals(viewer.getSubject())) {
            throw AgentTaskService.notFound();
        }
        if (!supervisor) {
            auth.requireActiveCustomer(viewer);
        }
        return detail(application, refunds.approval(application.id()), !supervisor);
    }

    @Transactional(readOnly = true)
    public JsonNode pending(Jwt viewer, int limit, String cursor) {
        requireSupervisor(viewer, false);
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid limit");
        }
        var after = decode(cursor);
        var rows = refunds.pending(after == null ? null : after.createdAt(), after == null ? null : after.id(), limit + 1);
        var result = json.createObjectNode();
        var items = result.putArray("items");
        for (var row : rows.stream().limit(limit).toList()) {
            items.addObject().put("applicationId", row.id().toString()).put("applicationNo", row.applicationNo())
                    .put("orderItemId", row.itemId().toString()).put("status", row.status())
                    .put("createdAt", businessTime(row.createdAt().toInstant(ZoneOffset.UTC)));
        }
        if (rows.size() > limit) {
            var row = rows.get(limit - 1);
            result.put("nextCursor", Base64.getUrlEncoder().withoutPadding().encodeToString(
                    (row.createdAt() + "|" + row.id()).getBytes(StandardCharsets.UTF_8)));
        } else {
            result.putNull("nextCursor");
        }
        return result;
    }

    private BigInteger requireSupervisor(Jwt jwt, boolean lock) {
        if (!jwt.getAudience().contains(SUPERVISOR_AUDIENCE) || !(jwt.getClaims().get("scope") instanceof String scope)
                || !Arrays.asList(scope.split(" ")).contains(APPROVE_SCOPE)) {
            throw AgentTaskService.forbidden();
        }
        var actor = id(jwt.getSubject());
        if ((lock ? refunds.lockSupervisor(actor) : refunds.supervisor(actor)) == null) {
            throw AgentTaskService.forbidden();
        }
        return actor;
    }

    private ObjectNode detail(RefundMapper.Application application, RefundMapper.Approval approval, boolean customer) {
        var snapshot = workflow.parse(application.snapshot());
        var body = json.createObjectNode().put("applicationId", application.id().toString())
                .put("applicationNo", application.applicationNo()).put("orderItemId", application.itemId().toString())
                .put("requestedQuantity", application.quantity()).put("status", application.status())
                .put("createdAt", businessTime(application.createdAt().toInstant(ZoneOffset.UTC)))
                .put("deliveredAt", snapshot.path("deliveredAt").asText())
                .put("eligibleUntil", snapshot.path("eligibleUntil").asText())
                .put("reason", application.reason());
        body.set("approval", approvalJson(approval, customer));
        return body;
    }

    private JsonNode approvalJson(RefundMapper.Approval approval, boolean customer) {
        if (approval == null) {
            return json.nullNode();
        }
        var body = json.createObjectNode().put("decision", approval.decision()).put("reason", approval.reason())
                .put("decidedAt", businessTime(approval.decidedAt().toInstant(ZoneOffset.UTC)));
        if (!customer) {
            body.put("approverUserId", approval.approverUserId().toString());
        }
        return body;
    }

    private RefundMapper.Application find(BigInteger id) {
        var application = refunds.byId(id);
        if (application == null) {
            throw AgentTaskService.notFound();
        }
        return application;
    }

    static Instant deliveredAt(RefundMapper.Item item, Instant evaluated) {
        if (!"SIGNED".equals(item.status())) {
            throw ineligible("CANCELLED".equals(item.status()) ? "ITEM_CANCELLED" : "ITEM_NOT_SIGNED");
        }
        if (item.deliveredAt() == null) {
            throw new Rejected(422, "REFUND_ELIGIBILITY_UNDETERMINED", "无法确定退款资格",
                    Map.of("reasonCode", "DELIVERY_TIME_MISSING"));
        }
        var delivered = item.deliveredAt().toInstant(ZoneOffset.UTC);
        if (delivered.isAfter(evaluated)) {
            throw ineligible("DELIVERY_NOT_EFFECTIVE");
        }
        return delivered;
    }

    static Instant eligibleUntil(Instant delivered, Instant evaluated, int windowDays) {
        if (windowDays < 1) {
            throw policyError("POLICY_INVALID");
        }
        var until = delivered.atZone(BusinessTime.SHANGHAI).plusDays(windowDays).toInstant();
        if (evaluated.isAfter(until)) {
            throw ineligible("REFUND_WINDOW_EXPIRED");
        }
        return until;
    }

    private static Rejected ineligible(String reason) {
        return new Rejected(422, "REFUND_INELIGIBLE", "当前订单项不符合退款规则", Map.of("reasonCode", reason));
    }

    private static Rejected policyError(String reason) {
        return new Rejected(422, "REFUND_POLICY_CONFIG_ERROR", "退款政策配置异常，申请未创建", Map.of("reasonCode", reason));
    }

    private static Rejected existing(RefundMapper.Application application) {
        return switch (application.status()) {
            case "APPROVED" -> new Rejected(409, "REFUND_ALREADY_APPROVED", "该订单项的退款申请已批准", reference(application));
            default -> new Rejected(409, "REFUND_ALREADY_EXISTS", "该订单项已有待审批申请", reference(application));
        };
    }

    private static Map<String, Object> reference(RefundMapper.Application application) {
        return Map.of("applicationId", application.id().toString(), "status", application.status());
    }

    private static String businessTime(Instant instant) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(BusinessTime.SHANGHAI));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static Cursor decode(String cursor) {
        if (cursor == null) {
            return null;
        }
        if (cursor.length() > 100 || !cursor.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid cursor");
        }
        var values = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("[|]", -1);
        if (values.length != 2) {
            throw new IllegalArgumentException("Invalid cursor");
        }
        try {
            var time = LocalDateTime.parse(values[0]);
            if (time.getYear() < 1000 || time.getYear() > 9999 || time.getNano() % 1000 != 0) {
                throw new IllegalArgumentException("Invalid cursor time");
            }
            return new Cursor(time, id(values[1]));
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("Invalid cursor", invalid);
        }
    }

    private record Cursor(LocalDateTime createdAt, BigInteger id) {}
}
