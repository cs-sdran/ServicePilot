package com.servicepilot.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.order.OrderQueryService;
import com.servicepilot.web.ApiError;
import com.servicepilot.web.ApiTraceFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("mysql & agent-http")
class AgentTaskController {
    static final String TASKS = "/api/v1/agent/tasks";
    static final String TASK = TASKS + "/{taskId}";
    static final String EVENTS = TASK + "/events";
    static final String CONTEXT = "/internal/v1/agent/tasks/{taskId}/context";
    static final String ORDER = "/internal/v1/orders/{orderNo}";
    static final String WARRANTY = ORDER + "/items/{orderItemId}/warranty";
    static final String INPUTS = TASK + "/inputs";
    static final String INPUT = "/internal/v1/agent/tasks/{taskId}/inputs/{inputId}";
    static final String DRAFT = "/internal/v1/agent/tasks/{taskId}/repair-confirmations";
    static final String DECISION = "/api/v1/repair-confirmations/{confirmationId}/decision";
    static final String TICKETS = "/internal/v1/repair-tickets";
    static final String TICKET = TICKETS + "/{ticketNo}";
    private final AgentTaskService tasks;
    private final AgentWorkflowService workflow;

    AgentTaskController(AgentTaskService tasks, AgentWorkflowService workflow) {
        this.tasks = tasks;
        this.workflow = workflow;
    }

    @PostMapping(TASKS)
    ResponseEntity<?> create(@RequestBody ObjectNode body, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt customer, HttpServletRequest request) {
        try {
            IdempotencyStore.requireKey(key);
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(ApiError.from(request, "IDEMPOTENCY_KEY_REQUIRED", "请提供有效的幂等键", false));
        }
        if (body.size() != 1 || !body.path("message").isTextual()) {
            throw new IllegalArgumentException("Invalid task body");
        }
        String message = body.path("message").textValue().strip();
        if (message.isEmpty() || message.codePointCount(0, message.length()) > 2000) {
            throw new IllegalArgumentException("Invalid message length");
        }
        var submission = tasks.submit(customer, key, message, ApiTraceFilter.traceId(request));
        var response = ResponseEntity.accepted();
        if (submission.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(submission.accepted());
    }

    @GetMapping(TASK)
    AgentTaskService.TaskView view(@PathVariable String taskId, @AuthenticationPrincipal Jwt customer) {
        return workflow.view(customer, taskId);
    }

    @GetMapping(TASKS)
    java.util.List<AgentTaskMapper.TaskSummary> recent(@AuthenticationPrincipal Jwt customer,
                                                     @RequestParam(defaultValue = "20") int limit) {
        return tasks.recent(customer, limit);
    }

    @GetMapping(EVENTS)
    AgentTaskService.Timeline events(@PathVariable String taskId, @AuthenticationPrincipal Jwt customer,
                                     @RequestParam(defaultValue = "0") long after,
                                     @RequestParam(defaultValue = "20") int limit) {
        return tasks.timeline(customer, taskId, after, limit);
    }

    @GetMapping(CONTEXT)
    AgentTaskService.Context context(@PathVariable String taskId, @RequestHeader(value = "X-Task-Id", required = false) String header,
                                     @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        return tasks.context(worker, header, taskId, ApiTraceFilter.traceId(request));
    }

    @GetMapping(ORDER)
    OrderQueryService.OrderDetail order(@PathVariable String orderNo, @RequestHeader(value = "X-Task-Id", required = false) String id,
                                       @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        return tasks.order(worker, id, ApiTraceFilter.traceId(request), orderNo);
    }

    @GetMapping(WARRANTY)
    JsonNode warranty(@PathVariable String orderNo, @PathVariable String orderItemId,
                              @RequestHeader(value = "X-Task-Id", required = false) String taskId,
                              @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        return workflow.warranty(worker, taskId, ApiTraceFilter.traceId(request), orderNo, orderItemId);
    }

    @GetMapping(INPUT)
    JsonNode input(@PathVariable String taskId, @PathVariable String inputId,
                   @RequestHeader(value = "X-Task-Id", required = false) String header,
                   @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        requireTaskHeader(taskId, header);
        return workflow.fetchInput(worker, taskId, ApiTraceFilter.traceId(request), AgentTaskService.uuid(inputId));
    }

    @PostMapping(INPUTS)
    ResponseEntity<?> submitInput(@PathVariable String taskId, @RequestBody ObjectNode body,
                                  @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                  @AuthenticationPrincipal Jwt customer) {
        requireKey(key);
        return write(workflow.submitInput(customer, taskId, key, body));
    }

    @PostMapping(DRAFT)
    ResponseEntity<?> draft(@PathVariable String taskId, @RequestBody ObjectNode body,
                            @RequestHeader(value = "X-Task-Id", required = false) String header,
                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        requireTaskHeader(taskId, header);
        requireKey(key);
        return write(workflow.draft(worker, taskId, ApiTraceFilter.traceId(request), key, body));
    }

    @PostMapping(DECISION)
    ResponseEntity<?> decide(@PathVariable String confirmationId, @RequestBody ObjectNode body,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt customer) {
        requireKey(key);
        return write(workflow.decide(customer, confirmationId, key, body));
    }

    @PostMapping(TICKETS)
    ResponseEntity<?> ticket(@RequestBody ObjectNode body, @RequestHeader(value = "X-Task-Id", required = false) String taskId,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        requireKey(key);
        return write(workflow.ticket(worker, taskId, ApiTraceFilter.traceId(request), key, body));
    }

    @GetMapping(TICKET)
    JsonNode verifyTicket(@PathVariable String ticketNo, @RequestHeader(value = "X-Task-Id", required = false) String taskId,
                          @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        return workflow.verifyTicket(worker, taskId, ApiTraceFilter.traceId(request), ticketNo);
    }

    private static void requireTaskHeader(String taskId, String header) {
        if (!AgentTaskService.uuid(taskId).equals(AgentTaskService.uuid(header))) {
            throw new IllegalArgumentException("Task ID mismatch");
        }
    }

    static void requireKey(String key) {
        try {
            IdempotencyStore.requireKey(key);
        } catch (IllegalArgumentException invalid) {
            throw new AgentTaskService.Rejected(400, "IDEMPOTENCY_KEY_REQUIRED", "请提供有效的幂等键");
        }
    }

    static ResponseEntity<?> write(AgentWorkflowService.Write result) {
        var response = ResponseEntity.status(result.status());
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.body());
    }

    @ExceptionHandler(AgentTaskService.Rejected.class)
    ResponseEntity<ApiError> rejected(AgentTaskService.Rejected error, HttpServletRequest request) {
        return ResponseEntity.status(error.status).body(ApiError.from(request, error.code, error.getMessage(), false, error.details));
    }

    @ExceptionHandler({IllegalArgumentException.class, org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> invalid(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.from(request, "VALIDATION_FAILED", "任务请求参数有误", false));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> unavailable(HttpServletRequest request) {
        return ResponseEntity.status(503).body(ApiError.from(request, "SERVICE_UNAVAILABLE", "任务服务暂不可用", true));
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<ApiError> storageError(HttpServletRequest request) {
        return ResponseEntity.internalServerError().body(ApiError.from(request, "INTERNAL_ERROR", "任务暂时无法处理", false));
    }
}
