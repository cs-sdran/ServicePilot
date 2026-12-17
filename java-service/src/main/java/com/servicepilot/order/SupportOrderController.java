package com.servicepilot.order;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & order-write-http")
class SupportOrderController {

    static final String PATH = "/api/v1/support/orders";
    static final String RECEIPT_PATH = PATH + "/{orderNo}/items/{orderItemId}/receipt";
    static final String DEVICE_PATH = PATH + "/{orderNo}/items/{orderItemId}/devices";
    private static final Pattern RECEIPT_TIME = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})");
    private static final Logger LOGGER = LoggerFactory.getLogger(SupportOrderController.class);
    private final OrderWriteService orders;

    SupportOrderController(OrderWriteService orders) {
        this.orders = orders;
    }

    @PostMapping(PATH)
    ResponseEntity<?> create(@RequestBody ObjectNode body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }
        var result = orders.createForSupport(SupportScope.from(support), key, toItems(body));
        return writeResponse(HttpStatus.CREATED, result.order(), result.replayed());
    }

    @PostMapping(RECEIPT_PATH)
    ResponseEntity<?> receive(@PathVariable String orderNo, @PathVariable String orderItemId,
                              @RequestBody ObjectNode body,
                              @RequestHeader(name = "Idempotency-Key", required = false) String key,
                              @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }
        var timestamp = body.path("deliveredAt");
        if (body.size() != 1 || !timestamp.isTextual() || !RECEIPT_TIME.matcher(timestamp.textValue()).matches()) {
            throw new IllegalArgumentException("Invalid receipt request");
        }
        var itemId = BusinessResourceId.parse(orderItemId)
                .orElseThrow(() -> new IllegalArgumentException("Invalid order item ID"));
        var result = orders.recordReceiptForSupport(SupportScope.from(support), key, orderNo, itemId,
                OffsetDateTime.parse(timestamp.textValue()).toInstant());
        return writeResponse(HttpStatus.OK, result.receipt(), result.replayed());
    }

    @PostMapping(DEVICE_PATH)
    ResponseEntity<?> registerDevice(@PathVariable String orderNo, @PathVariable String orderItemId,
                                     @RequestBody ObjectNode body,
                                     @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                     @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
        }
        var serial = body.path("serialNumber");
        if (body.size() != 1 || !serial.isTextual()) {
            throw new IllegalArgumentException("Invalid device registration request");
        }
        var itemId = BusinessResourceId.parse(orderItemId)
                .orElseThrow(() -> new IllegalArgumentException("Invalid order item ID"));
        var result = orders.registerDeviceForSupport(SupportScope.from(support), key, orderNo, itemId, serial.textValue());
        return writeResponse(HttpStatus.CREATED, result.device(), result.replayed());
    }

    private static <T> ResponseEntity<T> writeResponse(HttpStatus status, T body, boolean replayed) {
        var response = ResponseEntity.status(status);
        if (replayed) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(body);
    }

    private static List<OrderWriteService.Line> toItems(ObjectNode body) {
        var items = body.path("items");
        if (body.size() != 1 || !items.isArray() || items.isEmpty() || items.size() > OrderWriteService.MAX_ITEMS) {
            throw new IllegalArgumentException("Invalid order request");
        }
        var lines = new ArrayList<OrderWriteService.Line>(items.size());
        for (var item : items) {
            var product = item.path("productId");
            var quantity = item.path("quantity");
            if (!item.isObject() || item.size() != 2 || !product.isTextual()
                    || !quantity.isIntegralNumber() || !quantity.canConvertToInt()) {
                throw new IllegalArgumentException("Invalid order item");
            }
            var productId = BusinessResourceId.parse(product.textValue())
                    .orElseThrow(() -> new IllegalArgumentException("Invalid product ID"));
            lines.add(new OrderWriteService.Line(productId, quantity.intValue()));
        }
        return lines;
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class, DateTimeParseException.class})
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "订单操作参数有误", false);
    }

    @ExceptionHandler(OrderWriteService.Rejected.class)
    ResponseEntity<ApiError> rejected(OrderWriteService.Rejected failure, HttpServletRequest request) {
        String code = failure.reason().name();
        return switch (failure.reason()) {
            case FORBIDDEN -> error(request, HttpStatus.FORBIDDEN, code, "当前账号无售后订单操作权限", false);
            case RESOURCE_NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, code, "请求的订单、明细或客户不可访问", false);
            case CUSTOMER_INACTIVE -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, code, "客户已停用", false);
            case ORDER_PRODUCT_UNAVAILABLE -> error(request, HttpStatus.UNPROCESSABLE_ENTITY, code, "订单包含不可用的商品", false);
            case IDEMPOTENCY_CONFLICT -> error(request, HttpStatus.CONFLICT, code, "该幂等键已用于不同的订单内容", false);
            case ORDER_RECEIPT_STATE_CONFLICT ->
                    error(request, HttpStatus.CONFLICT, code, "订单项当前状态无法签收", false);
            case DEVICE_REGISTRATION_STATE_CONFLICT ->
                    error(request, HttpStatus.CONFLICT, code, "已取消的订单或订单项无法登记设备", false);
            case ORDER_ITEM_DEVICE_LIMIT ->
                    error(request, HttpStatus.CONFLICT, code, "该订单项的设备数量已达到购买数量", false);
            case DEVICE_SERIAL_ALREADY_REGISTERED ->
                    error(request, HttpStatus.CONFLICT, code, "该设备序列号已登记", false);
            case INVALID_DELIVERY_TIME ->
                    error(request, HttpStatus.UNPROCESSABLE_ENTITY, code, "签收时间须在下单时间与当前时间之间", false);
            case WARRANTY_POLICY_CONFIG_ERROR -> ResponseEntity.unprocessableEntity().body(
                    ApiError.from(request, code, "同一天匹配到多个保修政策版本", false,
                            Map.of("reasonCode", "POLICY_AMBIGUOUS")));
        };
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> unavailable(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                "订单操作暂时失败，请使用原幂等键重试", true);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiError> databaseFailure(HttpServletRequest request) {
        var error = ApiError.from(request, "INTERNAL_ERROR", "订单操作失败", false);
        LOGGER.error("Order write failed, traceId={}", error.traceId());
        return ResponseEntity.internalServerError().body(error);
    }

    private static ResponseEntity<ApiError> error(HttpServletRequest request, HttpStatus status, String code,
                                                   String message, boolean retryable) {
        return ResponseEntity.status(status).body(ApiError.from(request, code, message, retryable));
    }
}
