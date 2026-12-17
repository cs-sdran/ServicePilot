package com.servicepilot.product;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.support.SupportOperatorMapper;
import com.servicepilot.web.BusinessResourceId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & catalog-write-http")
class ProductWriteService {

    static final String CREATE_OPERATION = "CREATE_SUPPORT_CATALOG_PRODUCT";
    static final String EDIT_OPERATION = "EDIT_SUPPORT_CATALOG_PRODUCT";
    static final String STATUS_OPERATION = "CHANGE_SUPPORT_PRODUCT_STATUS";

    private final ProductCatalogMapper products;
    private final SupportOperatorMapper operators;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;
    private final Set<BigInteger> writerIds;

    ProductWriteService(ProductCatalogMapper products, SupportOperatorMapper operators, IdempotencyStore idempotency,
                        ObjectMapper json, @Value("${servicepilot.security.catalog-writer-ids:}") String configuredIds) {
        this.products = products;
        this.operators = operators;
        this.idempotency = idempotency;
        this.json = json;
        this.writerIds = Arrays.stream(configuredIds.split(","))
                .map(String::strip)
                .filter(id -> !id.isEmpty())
                .map(id -> BusinessResourceId.parse(id)
                        .orElseThrow(() -> new IllegalArgumentException("Invalid catalog writer ID")))
                .collect(Collectors.toUnmodifiableSet());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult create(BigInteger actorId, String key, String requestedSku, String requestedName, String requestedModel) {
        IdempotencyStore.requireKey(key);
        String sku = validateText(requestedSku.toUpperCase(Locale.ROOT), 64);
        String name = validateText(requestedName, 150);
        String model = validateText(requestedModel, 64);

        lockAuthorizedWriter(actorId);

        String owner = "user:" + actorId;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(sku).add(name).add(model));
        var prior = idempotency.findReplay(owner, CREATE_OPERATION, key, digest, ProductDetails.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new WriteResult(prior.orElseThrow(), true);
        }

        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        try {
            products.insert(sku, name, model, now);
        } catch (DuplicateKeyException failure) {
            throw new Rejected(Reason.PRODUCT_SKU_ALREADY_EXISTS);
        }
        var product = products.findActiveBySku(sku).orElseThrow();
        var result = new ProductDetails(product.id().toString(), product.sku(), product.name(), product.model(), "ACTIVE");
        idempotency.save(owner, CREATE_OPERATION, key, digest, 201, result, now);
        return new WriteResult(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult editDetails(BigInteger actorId, String key, BigInteger productId, String requestedName,
                                   String requestedModel) {
        IdempotencyStore.requireKey(key);
        if (requestedName == null && requestedModel == null) {
            throw new IllegalArgumentException("Expected product name or model");
        }
        String name = requestedName == null ? null : validateText(requestedName, 150);
        String model = requestedModel == null ? null : validateText(requestedModel, 64);

        lockAuthorizedWriter(actorId);
        var product = products.lockById(productId).orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        String owner = "user:" + actorId;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(productId.toString()).add(name).add(model));
        var prior = idempotency.findReplay(owner, EDIT_OPERATION, key, digest, ProductDetails.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new WriteResult(prior.orElseThrow(), true);
        }

        String currentName = name == null ? product.name() : name;
        String currentModel = model == null ? product.model() : model;
        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!currentName.equals(product.name()) || !currentModel.equals(product.model())) {
            products.editDetails(productId, currentName, currentModel, now);
        }
        var result = new ProductDetails(productId.toString(), product.sku(), currentName, currentModel, product.status());
        idempotency.save(owner, EDIT_OPERATION, key, digest, 200, result, now);
        return new WriteResult(result, false);
    }

    ProductDetails findDetails(BigInteger actorId, BigInteger productId) {
        requireWriterGrant(actorId);
        operators.findActiveSupport(actorId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var product = products.findDetails(productId).orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        return new ProductDetails(product.id().toString(), product.sku(), product.name(), product.model(), product.status());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult changeStatus(BigInteger actorId, String key, BigInteger productId, String requestedStatus) {
        IdempotencyStore.requireKey(key);
        String status = ProductStatus.valueOf(requestedStatus).name();
        lockAuthorizedWriter(actorId);
        var product = products.lockById(productId).orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        String owner = "user:" + actorId;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(productId.toString()).add(status));
        var prior = idempotency.findReplay(owner, STATUS_OPERATION, key, digest, ProductDetails.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new WriteResult(prior.orElseThrow(), true);
        }

        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!status.equals(product.status())) {
            products.updateStatus(productId, status, now);
        }
        var result = new ProductDetails(productId.toString(), product.sku(), product.name(), product.model(), status);
        idempotency.save(owner, STATUS_OPERATION, key, digest, 200, result, now);
        return new WriteResult(result, false);
    }

    private void lockAuthorizedWriter(BigInteger actorId) {
        requireWriterGrant(actorId);
        operators.lockActiveSupport(actorId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
    }

    private void requireWriterGrant(BigInteger actorId) {
        if (!writerIds.contains(actorId)) {
            throw new Rejected(Reason.FORBIDDEN);
        }
    }

    private static String validateText(String value, int maxLength) {
        String trimmed = value.strip();
        if (trimmed.isBlank() || trimmed.codePointCount(0, trimmed.length()) > maxLength
                || value.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Invalid product field");
        }
        return trimmed;
    }

    record ProductDetails(String productId, String sku, String name, String model, String status) {}

    record WriteResult(ProductDetails product, boolean replayed) {}

    enum Reason { FORBIDDEN, RESOURCE_NOT_FOUND, IDEMPOTENCY_CONFLICT, PRODUCT_SKU_ALREADY_EXISTS }

    private enum ProductStatus { ACTIVE, INACTIVE }

    static final class Rejected extends RuntimeException {
        private final Reason reason;

        Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        Reason reason() {
            return reason;
        }
    }
}
