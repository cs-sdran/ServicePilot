package com.servicepilot.directory;

import java.math.BigInteger;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicepilot.web.ApiError;
import com.servicepilot.web.BusinessResourceId;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & directory-admin-http")
class DirectoryAdminController {

    static final String CUSTOMERS = "/api/v1/support/admin/customers";
    static final String USERS = "/api/v1/support/admin/users";
    static final String USER_STATUS = USERS + "/{userId}/status";
    private final DirectoryAdminService directory;

    DirectoryAdminController(DirectoryAdminService directory) {
        this.directory = directory;
    }

    @GetMapping(CUSTOMERS)
    DirectoryAdminMapper.CustomerEntry customer(@AuthenticationPrincipal Jwt jwt,
                                                @RequestParam(name = "customerNo", required = false) String number) {
        return directory.findCustomer(actor(jwt), number);
    }

    @GetMapping(USERS)
    DirectoryAdminMapper.EmployeeEntry employee(@AuthenticationPrincipal Jwt jwt,
                                                @RequestParam(name = "username", required = false) String username) {
        return directory.findEmployee(actor(jwt), username);
    }

    @PostMapping(CUSTOMERS)
    ResponseEntity<?> createCustomer(@AuthenticationPrincipal Jwt jwt, @RequestBody ObjectNode body,
                                     @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                     HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        requireFieldCount(body, 2);
        return completed(HttpStatus.CREATED, directory.createCustomer(actor(jwt), key,
                text(body, "customerNo"), text(body, "displayName")));
    }

    @PostMapping(USERS)
    ResponseEntity<?> createEmployee(@AuthenticationPrincipal Jwt jwt, @RequestBody ObjectNode body,
                                     @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                     HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        requireFieldCount(body, 2);
        return completed(HttpStatus.CREATED, directory.createEmployee(actor(jwt), key,
                text(body, "username"), text(body, "roleCode")));
    }

    @PatchMapping(USER_STATUS)
    ResponseEntity<?> changeEmployeeStatus(@AuthenticationPrincipal Jwt jwt, @PathVariable String userId,
                                           @RequestBody ObjectNode body,
                                           @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                           HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        requireFieldCount(body, 1);
        var id = BusinessResourceId.parse(userId).orElseThrow(() -> new IllegalArgumentException("Invalid user ID"));
        return completed(HttpStatus.OK, directory.changeEmployeeStatus(actor(jwt), key, id, text(body, "status")));
    }

    private static BigInteger actor(Jwt jwt) {
        return new BigInteger(jwt.getSubject());
    }

    private static void requireFieldCount(ObjectNode body, int count) {
        if (body.size() != count) {
            throw new IllegalArgumentException("Unexpected directory fields");
        }
    }

    private static String text(ObjectNode body, String field) {
        var value = body.path(field);
        if (!value.isTextual()) {
            throw new IllegalArgumentException("Expected directory text");
        }
        return value.textValue();
    }

    private static <T> ResponseEntity<T> completed(HttpStatus status, DirectoryAdminService.WriteResult<T> result) {
        var response = ResponseEntity.status(status);
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.entity());
    }

    @ExceptionHandler(DirectoryAdminService.Rejected.class)
    ResponseEntity<ApiError> rejected(DirectoryAdminService.Rejected failure, HttpServletRequest request) {
        String code = failure.reason().name();
        return switch (failure.reason()) {
            case FORBIDDEN -> error(request, HttpStatus.FORBIDDEN, code, "当前账号无基础资料管理权限", false);
            case RESOURCE_NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, code, "基础资料不可访问", false);
            case IDEMPOTENCY_CONFLICT -> error(request, HttpStatus.CONFLICT, code, "幂等键已用于不同请求", false);
            case CUSTOMER_NUMBER_ALREADY_EXISTS -> error(request, HttpStatus.CONFLICT, code, "客户编号已存在", false);
            case USERNAME_ALREADY_EXISTS -> error(request, HttpStatus.CONFLICT, code, "用户名已存在", false);
            case SELF_DEACTIVATION_FORBIDDEN -> error(request, HttpStatus.CONFLICT, code, "当前操作员不能停用自己的账号", false);
        };
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "基础资料参数有误", false);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> unavailable(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "基础资料暂时不可用", true);
    }

    private static ResponseEntity<ApiError> missingKey(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
    }

    private static ResponseEntity<ApiError> error(HttpServletRequest request, HttpStatus status, String code,
                                                   String message, boolean retryable) {
        return ResponseEntity.status(status).body(ApiError.from(request, code, message, retryable));
    }
}
