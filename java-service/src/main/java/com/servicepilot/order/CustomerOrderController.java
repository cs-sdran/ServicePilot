package com.servicepilot.order;

import java.math.BigInteger;

import com.servicepilot.web.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & order-http")
class CustomerOrderController {

    static final String LIST_PATH = "/api/v1/orders";
    static final String PATH = LIST_PATH + "/{orderNo}";
    private final OrderQueryService orders;

    CustomerOrderController(OrderQueryService orders) {
        this.orders = orders;
    }

    @GetMapping(LIST_PATH)
    OrderQueryService.OrderPage list(@RequestParam(required = false) String cursor,
                                     @RequestParam(defaultValue = "20") String limit,
                                     @AuthenticationPrincipal Jwt customer) {
        var before = cursor == null ? null : OrderListCursor.parse(cursor);
        return orders.listForCustomer(new BigInteger(customer.getSubject()), before, Integer.parseInt(limit));
    }

    @GetMapping(PATH)
    ResponseEntity<?> detail(@PathVariable String orderNo, @AuthenticationPrincipal Jwt customer,
                             HttpServletRequest request) {
        if (orderNo.isBlank() || orderNo.length() > 32) {
            return ResponseEntity.badRequest().body(
                    ApiError.from(request, "VALIDATION_FAILED", "订单编号格式有误", false));
        }

        var order = orders.findForCustomer(orderNo, new BigInteger(customer.getSubject()));
        if (order.isEmpty()) {
            return ResponseEntity.status(404).body(
                    ApiError.from(request, "RESOURCE_NOT_FOUND", "订单不可访问", false));
        }
        return ResponseEntity.ok(order.orElseThrow());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        return ResponseEntity.status(503).body(
                ApiError.from(request, "SERVICE_UNAVAILABLE", "暂时无法查询订单，请稍后重试", true));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ApiError.from(request, "VALIDATION_FAILED", "订单查询参数有误", false));
    }
}
