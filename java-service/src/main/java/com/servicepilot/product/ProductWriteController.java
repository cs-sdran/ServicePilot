package com.servicepilot.product;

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
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & catalog-write-http")
class ProductWriteController {

    static final String PATH = "/api/v1/support/catalog/products";
    static final String DETAILS_PATH = PATH + "/{productId}";
    static final String STATUS_PATH = DETAILS_PATH + "/status";
    private final ProductWriteService catalog;

    ProductWriteController(ProductWriteService catalog) {
        this.catalog = catalog;
    }

    @PostMapping(PATH)
    ResponseEntity<?> create(@RequestBody ObjectNode body,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        if (body.size() != 3) {
            throw new IllegalArgumentException("Expected sku, name and model");
        }
        var result = catalog.create(new BigInteger(support.getSubject()), key, text(body, "sku"), text(body, "name"),
                text(body, "model"));
        return writeResponse(HttpStatus.CREATED, result);
    }

    @PatchMapping(DETAILS_PATH)
    ResponseEntity<?> editDetails(@PathVariable String productId, @RequestBody ObjectNode body,
                                  @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                  @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        int supportedFields = (body.has("name") ? 1 : 0) + (body.has("model") ? 1 : 0);
        if (supportedFields == 0 || supportedFields != body.size()) {
            throw new IllegalArgumentException("Expected product name or model");
        }
        String name = body.has("name") ? text(body, "name") : null;
        String model = body.has("model") ? text(body, "model") : null;
        var result = catalog.editDetails(new BigInteger(support.getSubject()), key, parseProductId(productId), name, model);
        return writeResponse(HttpStatus.OK, result);
    }

    @GetMapping(DETAILS_PATH)
    ProductWriteService.ProductDetails details(@PathVariable String productId, @AuthenticationPrincipal Jwt support) {
        return catalog.findDetails(new BigInteger(support.getSubject()), parseProductId(productId));
    }

    @PatchMapping(STATUS_PATH)
    ResponseEntity<?> changeStatus(@PathVariable String productId, @RequestBody ObjectNode body,
                                   @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                   @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        if (key == null || key.isEmpty()) {
            return missingKey(request);
        }
        if (body.size() != 1) {
            throw new IllegalArgumentException("Expected status");
        }
        var result = catalog.changeStatus(new BigInteger(support.getSubject()), key, parseProductId(productId),
                text(body, "status"));
        return writeResponse(HttpStatus.OK, result);
    }

    private static BigInteger parseProductId(String productId) {
        return BusinessResourceId.parse(productId).orElseThrow(() -> new IllegalArgumentException("Invalid product ID"));
    }

    private static ResponseEntity<ApiError> missingKey(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "请提供幂等键", false);
    }

    private static ResponseEntity<ProductWriteService.ProductDetails> writeResponse(HttpStatus status,
                                                                                   ProductWriteService.WriteResult result) {
        var response = ResponseEntity.status(status);
        if (result.replayed()) {
            response.header("Idempotency-Replayed", "true");
        }
        return response.body(result.product());
    }

    private static String text(ObjectNode body, String field) {
        var value = body.path(field);
        if (!value.isTextual()) {
            throw new IllegalArgumentException("Expected text field");
        }
        return value.textValue();
    }

    @ExceptionHandler(ProductWriteService.Rejected.class)
    ResponseEntity<ApiError> rejected(ProductWriteService.Rejected failure, HttpServletRequest request) {
        String code = failure.reason().name();
        return switch (failure.reason()) {
            case FORBIDDEN -> error(request, HttpStatus.FORBIDDEN, code, "当前账号无商品资料写入权限", false);
            case RESOURCE_NOT_FOUND -> error(request, HttpStatus.NOT_FOUND, code, "商品不可访问", false);
            case IDEMPOTENCY_CONFLICT -> error(request, HttpStatus.CONFLICT, code, "该幂等键已用于不同的商品写入请求", false);
            case PRODUCT_SKU_ALREADY_EXISTS -> error(request, HttpStatus.CONFLICT, code, "该商品 SKU 已存在", false);
        };
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return error(request, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "商品写入参数有误", false);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        return error(request, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", "暂时无法写入商品，请使用原幂等键重试", true);
    }

    private static ResponseEntity<ApiError> error(HttpServletRequest request, HttpStatus status, String code,
                                                   String message, boolean retryable) {
        return ResponseEntity.status(status).body(ApiError.from(request, code, message, retryable));
    }
}
