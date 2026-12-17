package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;
import com.servicepilot.web.AgentTelemetry;
import io.opentelemetry.api.trace.SpanKind;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.order.OrderQueryService;
import com.servicepilot.web.BusinessResourceId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & agent-http")
class AgentTaskService {
    private static final String CREATE_OPERATION = "AGENT_TASK_CREATE";
    private final AgentTaskMapper tasks;
    private final OrderQueryService orders;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;
    private final String workerSubject;

    AgentTaskService(AgentTaskMapper tasks, OrderQueryService orders, IdempotencyStore idempotency, ObjectMapper json,
                     @Value("${servicepilot.security.worker-subject}") String workerSubject) {
        if (!workerSubject.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("Invalid configured worker subject");
        }
        this.tasks = tasks;
        this.orders = orders;
        this.idempotency = idempotency;
        this.json = json;
        this.workerSubject = workerSubject;
    }

    @Transactional
    public Submission submit(Jwt customer, String key, String message, String traceId) {
        var customerId = new BigInteger(customer.getSubject());
        var actor = actor(customer);
        if (tasks.lockCustomerActor(actor, customerId) == null) {
            throw forbidden();
        }
        String scope = "agent-customer:" + actor;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(customerId.toString()).add(message));
        var replay = idempotency.findReplay(scope, CREATE_OPERATION, key, digest, Accepted.class,
                () -> new Rejected(409, "IDEMPOTENCY_CONFLICT", "幂等键已用于其他任务内容"));
        if (replay.isPresent()) {
            return new Submission(replay.orElseThrow(), true);
        }

        String id = UUID.randomUUID().toString();
        String traceparent = traceparent(traceId);
        tasks.insertTask(id, traceId, customerId, actor, workerSubject, message);
        tasks.insertStart(UUID.randomUUID().toString(), id, traceparent);
        var accepted = new Accepted(id, traceId, "QUEUED");
        idempotency.save(scope, CREATE_OPERATION, key, digest, 202, accepted, LocalDateTime.now(ZoneOffset.UTC));
        return new Submission(accepted, false);
    }

    static String traceparent(String traceId) {
        String active = AgentTelemetry.currentTraceparent();
        if (active != null && active.substring(3, 35).equals(traceId)) {
            return active;
        }
        String span = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return "00-" + traceId + "-" + span + "-01";
    }

    String resumeTraceparent(AgentTaskMapper.Task task) {
        String active = AgentTelemetry.currentTraceparent();
        String parent = active != null && active.substring(3, 35).equals(task.traceId())
                ? active : tasks.startTraceparent(task.id());
        if (parent == null) {
            return traceparent(task.traceId());
        }
        try (var span = AgentTelemetry.span("agent.resume.enqueue", SpanKind.INTERNAL, parent)) {
            span.span().setAttribute("servicepilot.task_id", task.id());
            return AgentTelemetry.currentTraceparent();
        }
    }

    TaskView view(Jwt customer, String id) {
        var task = ownedTask(customer, id);
        return new TaskView(task.id(), task.traceId(), task.status(), task.lastEventSeq(), readResult(task.resultJson()),
                task.errorCode(), null, task.reviewRequired());
    }

    private AgentTaskMapper.Task ownedTask(Jwt customer, String id) {
        var task = tasks.findTask(uuid(id));
        if (task == null || !task.customerId().toString().equals(customer.getSubject())) {
            throw notFound();
        }
        requireActiveCustomer(customer);
        return task;
    }

    java.util.List<AgentTaskMapper.TaskSummary> recent(Jwt customer, int limit) {
        requireLimit(limit);
        requireActiveCustomer(customer);
        return tasks.recentTasks(new BigInteger(customer.getSubject()), limit);
    }

    Timeline timeline(Jwt customer, String id, long after, int limit) {
        requireLimit(limit);
        if (after < 0) {
            throw new IllegalArgumentException("Negative event sequence");
        }
        var task = ownedTask(customer, id);
        var rows = tasks.timeline(task.id(), after, limit + 1);
        if (rows.size() <= limit) {
            return new Timeline(rows, null);
        }
        return new Timeline(rows.subList(0, limit), rows.get(limit - 1).sequence());
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > 50) {
            throw new IllegalArgumentException("Limit outside 1–50");
        }
    }

    void requireActiveCustomer(Jwt customer) {
        if (tasks.activeCustomerActor(actor(customer), new BigInteger(customer.getSubject())) == null) {
            throw forbidden();
        }
    }

    Context context(Jwt worker, String taskHeader, String pathId, String traceId) {
        if (!uuid(pathId).equals(uuid(taskHeader))) {
            throw new IllegalArgumentException("Task ID mismatch");
        }
        var task = authorizeWorker(worker, taskHeader, traceId);
        return new Context(task.id(), task.customerId().toString(), task.requestText(), task.status(), task.intent(), task.lastEventSeq());
    }

    OrderQueryService.OrderDetail order(Jwt worker, String taskId, String traceId, String orderNo) {
        if (orderNo.isBlank() || orderNo.length() > 32) {
            throw new IllegalArgumentException("Invalid order number");
        }
        var task = authorizeWorker(worker, taskId, traceId);
        return orders.findForCustomer(orderNo, task.customerId()).orElseThrow(AgentTaskService::notFound);
    }

    AgentTaskMapper.Task authorizeWorker(Jwt worker, String taskId, String traceId) {
        var task = workerTask(worker, taskId, traceId);
        boolean allowedState = task.status().equals("QUEUED") || task.status().equals("RUNNING")
                || (java.util.Set.of("WAITING_CUSTOMER", "WAITING_APPROVAL").contains(task.status())
                    && tasks.resumeDispatched(task.id(), task.waitId()) > 0);
        if (!allowedState) {
            throw forbidden();
        }
        return task;
    }

    AgentTaskMapper.Task workerTask(Jwt worker, String taskId, String traceId) {
        if (!(worker.getClaims().get("scope") instanceof String scope)
                || !Arrays.asList(scope.split(" ")).contains("agent:orders:read")) {
            throw forbidden();
        }
        var task = tasks.findTask(uuid(taskId));
        if (task == null || !task.workerSubject().equals(worker.getSubject()) || !task.traceId().equals(traceId)) {
            throw notFound();
        }
        if (tasks.dispatched(task.id()) == 0) {
            throw forbidden();
        }
        return task;
    }

    static BigInteger actor(Jwt customer) {
        if (!(customer.getClaims().get("user_id") instanceof String actor)) {
            throw forbidden();
        }
        return BusinessResourceId.parse(actor).orElseThrow(AgentTaskService::forbidden);
    }

    static String uuid(String id) {
        if (id == null || !UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException("Invalid task UUID");
        }
        return id;
    }

    private JsonNode readResult(String value) {
        try {
            return value == null ? null : json.readTree(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Invalid stored task result", invalid);
        }
    }

    static Rejected forbidden() {
        return new Rejected(403, "TASK_OPERATION_FORBIDDEN", "当前凭证无权进行此任务操作");
    }

    static Rejected notFound() {
        return new Rejected(404, "RESOURCE_NOT_FOUND", "资源不可访问");
    }

    record Accepted(String taskId, String traceId, String status) {}
    record Submission(Accepted accepted, boolean replayed) {}
    record Timeline(java.util.List<AgentTaskMapper.TimelineEvent> items, Long nextAfter) {}
    record Context(String taskId, String customerId, String requestText, String status, String intent, long lastEventSeq) {}
    record TaskView(String taskId, String traceId, String status, long lastEventSeq, JsonNode result,
                    String reasonCode, @com.fasterxml.jackson.annotation.JsonProperty("wait") JsonNode waitDetails,
                    boolean reviewRequired) {}

    static final class Rejected extends RuntimeException {
        final int status;
        final String code;
        final java.util.Map<String, Object> details;

        Rejected(int status, String code, String message) {
            this(status, code, message, java.util.Map.of());
        }

        Rejected(int status, String code, String message, java.util.Map<String, Object> details) {
            super(message);
            this.status = status;
            this.code = code;
            this.details = details;
        }
    }
}
