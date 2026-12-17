package com.servicepilot.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.web.ApiError;
import com.servicepilot.web.ApiTraceFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("mysql & agent-http & refund-http")
class RefundController {
    static final String INTERNAL = "/internal/v1/refund-applications";
    static final String INTERNAL_ITEM = INTERNAL + "/{applicationId}";
    static final String PUBLIC = "/api/v1/refund-applications";
    static final String PUBLIC_ITEM = PUBLIC + "/{applicationId}";
    static final String DECISIONS = PUBLIC_ITEM + "/decisions";

    private final RefundService service;

    RefundController(RefundService service) {
        this.service = service;
    }

    @PostMapping(INTERNAL)
    ResponseEntity<?> submit(@RequestBody ObjectNode body, @RequestHeader(value = "X-Task-Id", required = false) String task,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        AgentTaskController.requireKey(key);
        return AgentTaskController.write(service.submit(worker, task, ApiTraceFilter.traceId(request), key, body));
    }

    @GetMapping(INTERNAL_ITEM)
    JsonNode verify(@PathVariable String applicationId, @RequestHeader(value = "X-Task-Id", required = false) String task,
                    @AuthenticationPrincipal Jwt worker, HttpServletRequest request) {
        return service.workerDetail(worker, task, ApiTraceFilter.traceId(request), applicationId);
    }

    @GetMapping(PUBLIC_ITEM)
    JsonNode detail(@PathVariable String applicationId, @AuthenticationPrincipal Jwt viewer) {
        return service.publicDetail(viewer, applicationId);
    }

    @GetMapping(PUBLIC)
    JsonNode pending(@RequestParam(defaultValue = "PENDING_APPROVAL") String status, @RequestParam(defaultValue = "20") int limit,
                     @RequestParam(required = false) String cursor, @AuthenticationPrincipal Jwt supervisor) {
        if (!"PENDING_APPROVAL".equals(status)) {
            throw new IllegalArgumentException("Invalid list status");
        }
        return service.pending(supervisor, limit, cursor);
    }

    @PostMapping(DECISIONS)
    ResponseEntity<?> decide(@PathVariable String applicationId, @RequestBody ObjectNode body,
                             @RequestHeader(value = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt supervisor) {
        AgentTaskController.requireKey(key);
        return AgentTaskController.write(service.decide(supervisor, applicationId, key, body));
    }

    @ExceptionHandler(AgentTaskService.Rejected.class)
    ResponseEntity<ApiError> rejected(AgentTaskService.Rejected error, HttpServletRequest request) {
        return ResponseEntity.status(error.status).body(ApiError.from(request, error.code, error.getMessage(), false, error.details));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> invalid(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(ApiError.from(request, "VALIDATION_FAILED", "退款请求参数有误", false));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> unavailable(HttpServletRequest request) {
        return ResponseEntity.status(503).body(ApiError.from(request, "SERVICE_UNAVAILABLE", "退款服务暂不可用", true));
    }

    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<ApiError> storageError(HttpServletRequest request) {
        return ResponseEntity.internalServerError().body(ApiError.from(request, "INTERNAL_ERROR", "退款暂时无法处理", false));
    }
}
