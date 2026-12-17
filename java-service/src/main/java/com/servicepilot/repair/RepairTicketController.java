package com.servicepilot.repair;

import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.support.SupportScope;
import com.servicepilot.web.ApiError;
import com.servicepilot.web.BusinessResourceId;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

@RestController
@Profile("mysql & repair-http")
class RepairTicketController {

    static final String PATH = "/api/v1/repair-tickets";
    static final String DETAIL_PATH = PATH + "/{ticketNo}";
    static final String TRANSITION_PATH = DETAIL_PATH + "/transitions";
    static final String ARCHIVE_PATH = DETAIL_PATH + "/archive";
    private static final Logger LOGGER = LoggerFactory.getLogger(RepairTicketController.class);
    private static final Set<String> REQUEST_FIELDS = Set.of(
            "orderNo", "orderItemId", "deviceInstanceId", "faultSummary", "recommendation");
    private static final Set<String> TRANSITION_FIELDS = Set.of("toStatus", "note");

    private final RepairTicketService service;

    RepairTicketController(RepairTicketService service) {
        this.service = service;
    }

    @GetMapping(PATH)
    RepairTicketService.TicketPage list(@RequestParam(required = false) String status,
                                       @RequestParam(required = false) String cursor,
                                       @RequestParam(defaultValue = "20") String limit,
                                       @RequestParam(defaultValue = "false") String archived,
                                       @AuthenticationPrincipal Jwt support) {
        var scope = SupportScope.from(support);
        var filter = status == null ? null : TicketStatus.valueOf(status);
        var beforeId = cursor == null ? null : BusinessResourceId.parse(cursor)
                .orElseThrow(() -> new IllegalArgumentException("Invalid cursor"));
        if (!"true".equals(archived) && !"false".equals(archived)) {
            throw new IllegalArgumentException("Invalid archive filter");
        }
        return service.listForSupport(scope.actorUserId(), scope.customerId(), filter, beforeId, Integer.parseInt(limit),
                Boolean.parseBoolean(archived));
    }

    @GetMapping(DETAIL_PATH)
    RepairTicketService.TicketDetails detail(@PathVariable String ticketNo, @AuthenticationPrincipal Jwt support) {
        var scope = SupportScope.from(support);
        return service.findForSupport(scope.actorUserId(), scope.customerId(), ticketNo);
    }

    @PostMapping(PATH)
    ResponseEntity<?> create(@RequestBody ObjectNode body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                             @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (idempotencyKey == null || idempotencyKey.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }

        var scope = SupportScope.from(support);
        var creation = service.createForSupport(scope.actorUserId(), scope.customerId(), idempotencyKey, toCommand(body));

        return writeResponse(HttpStatus.CREATED, creation.ticket(), creation.replayed());
    }

    @PostMapping(TRANSITION_PATH)
    ResponseEntity<?> changeStatus(@PathVariable String ticketNo, @RequestBody ObjectNode body,
                                   @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                   @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (idempotencyKey == null || idempotencyKey.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }
        validateFields(body, TRANSITION_FIELDS);
        var change = new RepairTicketService.TransitionRequest(TicketStatus.valueOf(text(body, "toStatus", false)),
                text(body, "note", true));
        var scope = SupportScope.from(support);
        var result = service.changeStatusForSupport(scope.actorUserId(), scope.customerId(), ticketNo, idempotencyKey, change);
        return writeResponse(HttpStatus.OK, result.change(), result.replayed());
    }

    @PostMapping(ARCHIVE_PATH)
    ResponseEntity<?> archive(@PathVariable String ticketNo, @RequestBody(required = false) ObjectNode body,
                              @RequestHeader(name = "Idempotency-Key", required = false) String key,
                              @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }
        if (body != null && !body.isEmpty()) {
            throw new IllegalArgumentException("Archive does not accept request fields");
        }
        var scope = SupportScope.from(support);
        var result = service.archiveForSupport(scope.actorUserId(), scope.customerId(), ticketNo, key);
        return writeResponse(HttpStatus.OK, result.ticket(), result.replayed());
    }

    private static <T> ResponseEntity<T> writeResponse(HttpStatus status, T body, boolean replayed) {
        var response = ResponseEntity.status(status);
        if (replayed) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(body);
    }

    private static RepairTicketService.CreateRequest toCommand(ObjectNode body) {
        validateFields(body, REQUEST_FIELDS);
        return new RepairTicketService.CreateRequest(text(body, "orderNo", false), id(body, "orderItemId"),
                id(body, "deviceInstanceId"), text(body, "faultSummary", false), text(body, "recommendation", true));
    }

    private static void validateFields(ObjectNode body, Set<String> allowedFields) {
        for (var fields = body.fieldNames(); fields.hasNext();) {
            if (!allowedFields.contains(fields.next())) {
                throw new IllegalArgumentException("Unsupported request field");
            }
        }
    }

    private static BigInteger id(ObjectNode body, String field) {
        return BusinessResourceId.parse(text(body, field, false))
                .orElseThrow(() -> new IllegalArgumentException("Invalid " + field));
    }

    private static String text(ObjectNode body, String field, boolean optional) {
        var value = body.get(field);
        if ((value == null || value.isNull()) && optional) {
            return null;
        }
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value.textValue();
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        String message = HttpMethod.GET.matches(request.getMethod()) ? "工单查询参数有误" : "工单请求或幂等键格式有误";
        return ResponseEntity.badRequest().body(
                ApiError.from(request, "VALIDATION_FAILED", message, false));
    }

    @ExceptionHandler(RepairTicketService.Rejected.class)
    ResponseEntity<ApiError> rejected(RepairTicketService.Rejected failure, HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        boolean ticketOperation = HttpMethod.GET.matches(request.getMethod())
                || TRANSITION_PATH.equals(pattern) || ARCHIVE_PATH.equals(pattern);
        return switch (failure.reason()) {
            case FORBIDDEN -> error(request, HttpStatus.FORBIDDEN, failure.reason().name(), "当前账号无售后工单操作权限", false);
            case RESOURCE_NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, failure.reason().name(),
                    ticketOperation ? "工单不可访问" : "订单项或设备不可访问", false);
            case IDEMPOTENCY_CONFLICT -> error(request, HttpStatus.CONFLICT, failure.reason().name(), "该幂等键已用于同一操作的不同请求内容", false);
            case TICKET_STATE_CONFLICT -> ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.from(request,
                    failure.reason().name(), "工单无法从当前状态推进到指定状态", false, failure.details()));
            case TICKET_ARCHIVE_REQUIRES_CLOSED -> ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.from(request,
                    failure.reason().name(), "工单关闭后才可归档", false, failure.details()));
            case TICKET_ALREADY_ARCHIVED -> error(request, HttpStatus.CONFLICT, failure.reason().name(), "工单已归档", false);
            case ORDER_ITEM_NOT_SERVICEABLE -> ResponseEntity.unprocessableEntity().body(ApiError.from(request,
                    failure.reason().name(), "该订单项尚未签收，无法创建维修工单", false, Map.of("reasonCode", "ITEM_NOT_SIGNED")));
        };
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        String message = HttpMethod.GET.matches(request.getMethod()) ? "暂时无法查询工单，请稍后重试"
                : "工单操作暂时失败，请使用原幂等键重试";
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", message, true);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiError> databaseFailure(HttpServletRequest request) {
        String message = HttpMethod.GET.matches(request.getMethod()) ? "工单查询失败" : "工单写入失败";
        var error = ApiError.from(request, "INTERNAL_ERROR", message, false);
        LOGGER.error("Repair ticket database access failed, traceId={}", error.traceId());
        return ResponseEntity.internalServerError().body(error);
    }

    private static ResponseEntity<ApiError> error(HttpServletRequest request, HttpStatus status, String code,
                                                   String message, boolean retryable) {
        return ResponseEntity.status(status).body(ApiError.from(request, code, message, retryable));
    }

}
