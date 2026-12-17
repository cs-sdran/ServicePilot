package com.servicepilot.product;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

import com.servicepilot.support.SupportOperatorMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("mysql & catalog-http")
class ProductCatalogService {

    private final SupportOperatorMapper operators;
    private final ProductCatalogMapper products;

    ProductCatalogService(SupportOperatorMapper operators, ProductCatalogMapper products) {
        this.operators = operators;
        this.products = products;
    }

    Optional<ProductSummary> findForSupport(BigInteger operatorId, String requestedSku) {
        requireActiveSupport(operatorId);
        String sku = requestedSku == null ? "" : requestedSku.strip();
        if (sku.isBlank() || sku.codePointCount(0, sku.length()) > 64
                || sku.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid SKU");
        }
        return products.findActiveBySku(sku).map(ProductSummary::from);
    }

    ProductPage listForSupport(BigInteger operatorId, BigInteger beforeId, int limit) {
        requireActiveSupport(operatorId);
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Invalid page size");
        }
        var rows = products.listActive(beforeId, limit + 1);
        var items = rows.stream().limit(limit).map(ProductSummary::from).toList();
        String nextCursor = rows.size() > limit ? items.getLast().productId() : null;
        return new ProductPage(items, nextCursor);
    }

    private void requireActiveSupport(BigInteger operatorId) {
        if (operators.findActiveSupport(operatorId).isEmpty()) {
            throw new Forbidden();
        }
    }

    record ProductSummary(String productId, String sku, String name, String model) {
        static ProductSummary from(ProductCatalogMapper.Product product) {
            return new ProductSummary(product.id().toString(), product.sku(), product.name(), product.model());
        }
    }

    record ProductPage(List<ProductSummary> items, String nextCursor) {}

    static final class Forbidden extends RuntimeException {}
}
