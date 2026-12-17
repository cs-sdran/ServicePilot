package com.servicepilot.customer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.support.SupportScope;
import com.servicepilot.web.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & customer-profile-http")
class CustomerProfileController {

    static final String PATH = "/api/v1/support/customers/current";
    static final String STATUS_PATH = PATH + "/status";
    private final CustomerProfileService customers;

    CustomerProfileController(CustomerProfileService customers) {
        this.customers = customers;
    }

    @GetMapping(PATH)
    ResponseEntity<?> current(@AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        requireNoQueryParameters(request);
        return ResponseEntity.ok(customers.findAuthorizedCustomer(SupportScope.from(support))
                .orElseThrow(CustomerProfileService.NotFound::new));
    }

    @PatchMapping(PATH)
    ResponseEntity<?> rename(@RequestBody ObjectNode body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        requireNoQueryParameters(request);
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        var name = body.path("displayName");
        if (body.size() != 1 || !name.isTextual()) {
            throw new IllegalArgumentException("Expected displayName");
        }
        return writeResponse(customers.renameAuthorizedCustomer(SupportScope.from(support), key, name.textValue()));
    }

    @PatchMapping(STATUS_PATH)
    ResponseEntity<?> changeStatus(@RequestBody ObjectNode body,
                                   @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                   @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        requireNoQueryParameters(request);
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        var status = body.path("status");
        if (body.size() != 1 || !status.isTextual()) {
            throw new IllegalArgumentException("Expected status");
        }
        return writeResponse(customers.changeAuthorizedCustomerStatus(SupportScope.from(support), key, status.textValue()));
    }

    private static ResponseEntity<ApiError> missingKey(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ApiError.from(request, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false));
    }

    private static ResponseEntity<CustomerProfileService.CustomerProfile> writeResponse(CustomerProfileService.ProfileUpdate result) {
        var response = ResponseEntity.ok();
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.profile());
    }

    private static void requireNoQueryParameters(HttpServletRequest request) {
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()) {
            throw new IllegalArgumentException("Customer profile does not accept query parameters");
        }
    }

    @ExceptionHandler(CustomerProfileService.Forbidden.class)
    ResponseEntity<ApiError> forbidden(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                ApiError.from(request, "FORBIDDEN", "当前账号无售后客户资料操作权限", false));
    }

    @ExceptionHandler(CustomerProfileService.NotFound.class)
    ResponseEntity<ApiError> notFound(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiError.from(request, "RESOURCE_NOT_FOUND", "客户不可访问", false));
    }

    @ExceptionHandler(CustomerProfileService.Conflict.class)
    ResponseEntity<ApiError> conflict(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiError.from(request, "IDEMPOTENCY_CONFLICT", "该幂等键已用于不同的客户资料请求", false));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ApiError.from(request, "VALIDATION_FAILED", "客户资料操作参数有误", false));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                ApiError.from(request, "SERVICE_UNAVAILABLE", "暂时无法访问客户资料，请稍后重试", true));
    }
}
