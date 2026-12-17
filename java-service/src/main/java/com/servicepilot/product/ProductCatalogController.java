package com.servicepilot.product;

import java.math.BigInteger;

import com.servicepilot.web.ApiError;
import com.servicepilot.web.BusinessResourceId;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("mysql & catalog-http")
class ProductCatalogController {

    static final String PATH = "/api/v1/support/products";
    static final String AVAILABLE_PATH = PATH + "/available";
    private final ProductCatalogService catalog;

    ProductCatalogController(ProductCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping(PATH)
    ResponseEntity<?> find(@RequestParam(name = "sku", required = false) String sku,
                           @AuthenticationPrincipal Jwt support, HttpServletRequest request) {
        var product = catalog.findForSupport(new BigInteger(support.getSubject()), sku);
        if (product.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                    ApiError.from(request, "RESOURCE_NOT_FOUND", "商品不可选用", false));
        }
        return ResponseEntity.ok(product.orElseThrow());
    }

    @GetMapping(AVAILABLE_PATH)
    ProductCatalogService.ProductPage listAvailable(@RequestParam(name = "cursor", required = false) String cursor,
                                                     @RequestParam(name = "limit", required = false) String limit,
                                                     @AuthenticationPrincipal Jwt support) {
        var beforeId = cursor == null ? null : BusinessResourceId.parse(cursor)
                .orElseThrow(() -> new IllegalArgumentException("Invalid product cursor"));
        int pageSize = limit == null ? 20 : Integer.parseInt(limit);
        return catalog.listForSupport(new BigInteger(support.getSubject()), beforeId, pageSize);
    }

    @ExceptionHandler(ProductCatalogService.Forbidden.class)
    ResponseEntity<ApiError> forbidden(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                ApiError.from(request, "FORBIDDEN", "当前账号无售后商品查询权限", false));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> invalidInput(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ApiError.from(request, "VALIDATION_FAILED", "商品查询参数有误", false));
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<ApiError> databaseUnavailable(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                ApiError.from(request, "SERVICE_UNAVAILABLE", "暂时无法查询商品，请稍后重试", true));
    }
}
