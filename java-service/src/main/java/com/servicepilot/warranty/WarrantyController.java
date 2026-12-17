package com.servicepilot.warranty;

import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDate;

import com.servicepilot.web.ApiError;
import com.servicepilot.web.BusinessResourceId;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & warranty-http")
public class WarrantyController {

    static final String PATH = "/api/v1/orders/{orderNo}/items/{orderItemId}/warranty";

    private final WarrantyQueryService service;
    private final Clock businessClock;

    public WarrantyController(WarrantyQueryService service, Clock businessClock) {
        this.service = service;
        this.businessClock = businessClock;
    }

    @GetMapping(PATH)
    public ResponseEntity<?> findWarranty(@PathVariable String orderNo, @PathVariable String orderItemId,
                                          @AuthenticationPrincipal Jwt customer, HttpServletRequest request) {
        var itemId = BusinessResourceId.parse(orderItemId);
        if (itemId.isEmpty() || orderNo.isBlank() || orderNo.length() > 32) {
            return ResponseEntity.badRequest().body(
                    ApiError.from(request, "VALIDATION_FAILED",
                            "订单号或订单项 ID 格式有误，订单项 ID 须为 1 到 18446744073709551615 的正整数", false));
        }

        BigInteger customerId = new BigInteger(customer.getSubject());
        var result = service.findForCustomer(orderNo, itemId.orElseThrow(), customerId, LocalDate.now(businessClock));
        if (result.isEmpty()) {
            return ResponseEntity.status(404).body(
                    ApiError.from(request, "RESOURCE_NOT_FOUND", "订单或订单项不可访问", false));
        }
        return ResponseEntity.ok(WarrantyResponse.from(result.orElseThrow()));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        return ResponseEntity.status(503).body(
                ApiError.from(request, "SERVICE_UNAVAILABLE", "暂时无法查询保修，请稍后重试", true));
    }

    public record WarrantyResponse(
            String orderItemId,
            WarrantyCalculator.Status status,
            LocalDate signedOn,
            LocalDate expiresOn,
            LocalDate evaluatedOn,
            WarrantyQueryService.Rule rule,
            WarrantyCalculator.ReasonCode reasonCode
    ) {
        public static WarrantyResponse from(WarrantyQueryService.Result result) {
            var evaluation = result.evaluation();
            return new WarrantyResponse(result.orderItemId().toString(), evaluation.status(), evaluation.signedOn(),
                    evaluation.expiresOn(), evaluation.evaluatedOn(), result.rule(), evaluation.reasonCode());
        }
    }
}
