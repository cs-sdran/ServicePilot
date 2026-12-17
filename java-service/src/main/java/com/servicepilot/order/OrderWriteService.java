package com.servicepilot.order;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.BusinessTime;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.support.SupportOperatorMapper;
import com.servicepilot.support.SupportScope;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql")
public class OrderWriteService {

    static final String OPERATION = "CREATE_SUPPORT_ORDER";
    static final String RECEIPT_OPERATION = "SIGN_SUPPORT_ORDER_ITEM";
    static final String REGISTER_DEVICE_OPERATION = "REGISTER_SUPPORT_ORDER_DEVICE";
    static final int MAX_ITEMS = 100;

    private final OrderWriteMapper orders;
    private final SupportOperatorMapper operators;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;

    OrderWriteService(OrderWriteMapper orders, SupportOperatorMapper operators,
                      IdempotencyStore idempotency, ObjectMapper json) {
        this.orders = orders;
        this.operators = operators;
        this.idempotency = idempotency;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation createForSupport(SupportScope scope, String idempotencyKey, List<Line> requestedItems) {
        IdempotencyStore.requireKey(idempotencyKey);
        if (requestedItems.isEmpty() || requestedItems.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("Invalid order item count");
        }
        var items = List.copyOf(requestedItems);
        operators.lockActiveSupport(scope.actorUserId()).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        String customerStatus = orders.lockCustomerStatus(scope.customerId())
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String owner = "user:" + scope.actorUserId();
        var fields = json.createArrayNode().add(scope.customerId().toString());
        for (var line : items) {
            fields.addArray().add(line.productId().toString()).add(line.quantity());
        }
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(owner, OPERATION, idempotencyKey, digest, CreatedOrder.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new Creation(prior.orElseThrow(), true);
        }

        if (!"ACTIVE".equals(customerStatus)) {
            throw new Rejected(Reason.CUSTOMER_INACTIVE);
        }
        var productIds = items.stream().map(Line::productId).distinct().sorted().toList();
        var activeProducts = orders.lockProducts(productIds).stream()
                .filter(product -> "ACTIVE".equals(product.status()))
                .collect(Collectors.toMap(OrderWriteMapper.Product::id, Function.identity()));
        if (activeProducts.size() != productIds.size()) {
            throw new Rejected(Reason.ORDER_PRODUCT_UNAVAILABLE);
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime placedAtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String orderNo = "SP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 29).toUpperCase(Locale.ROOT);
        orders.insertOrder(orderNo, scope.customerId(), placedAtUtc);
        BigInteger orderId = orders.findOrderId(orderNo);
        for (int index = 0; index < items.size(); index++) {
            var line = items.get(index);
            orders.insertItem(orderId, index + 1, activeProducts.get(line.productId()), line.quantity(), placedAtUtc);
        }

        var result = new CreatedOrder(orderNo, "PLACED", now);
        idempotency.save(owner, OPERATION, idempotencyKey, digest, 201, result, placedAtUtc);
        return new Creation(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Receipt recordReceiptForSupport(SupportScope scope, String key, String orderNo, BigInteger itemId,
                                           Instant deliveredAt) {
        IdempotencyStore.requireKey(key);
        if (orderNo.isBlank() || orderNo.length() > 32 || deliveredAt.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("Invalid order receipt");
        }

        operators.lockActiveSupport(scope.actorUserId()).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var order = orders.lockOrder(orderNo, scope.customerId())
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        var item = orders.lockItem(order.id(), itemId).orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String owner = "user:" + scope.actorUserId();
        var fields = json.createArrayNode().add(scope.customerId().toString()).add(order.orderNo())
                .add(itemId.toString()).add(deliveredAt.toString());
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(owner, RECEIPT_OPERATION, key, digest, RecordedReceipt.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new Receipt(prior.orElseThrow(), true);
        }

        if (!("PLACED".equals(order.status()) || "PARTIALLY_SIGNED".equals(order.status()))
                || !"PENDING_SIGNATURE".equals(item.status())) {
            throw new Rejected(Reason.ORDER_RECEIPT_STATE_CONFLICT);
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (deliveredAt.isBefore(order.placedAtUtc().toInstant(ZoneOffset.UTC)) || deliveredAt.isAfter(now)) {
            throw new Rejected(Reason.INVALID_DELIVERY_TIME);
        }

        var deliveredInShanghai = deliveredAt.atZone(BusinessTime.SHANGHAI);
        LocalDate signedOn = deliveredInShanghai.toLocalDate();
        // Policy writers take an exclusive lock on the product before changing its effective periods.
        orders.lockProducts(List.of(item.productId()));
        var policies = orders.findApplicablePolicies(item.productId(), signedOn);
        if (policies.size() > 1) {
            throw new Rejected(Reason.WARRANTY_POLICY_CONFIG_ERROR);
        }
        BigInteger policyId = policies.isEmpty() ? null : policies.getFirst();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (orders.recordReceipt(itemId, LocalDateTime.ofInstant(deliveredAt, ZoneOffset.UTC), policyId, nowUtc) != 1) {
            throw new IllegalStateException("Locked order item could not be signed");
        }
        String orderStatus = orders.countPendingItems(order.id()) == 0 ? "SIGNED" : "PARTIALLY_SIGNED";
        orders.updateOrderStatus(order.id(), orderStatus, nowUtc);

        var result = new RecordedReceipt(order.orderNo(), itemId.toString(), "SIGNED", orderStatus,
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(deliveredInShanghai), signedOn,
                policyId == null ? null : policyId.toString());
        idempotency.save(owner, RECEIPT_OPERATION, key, digest, 200, result, nowUtc);
        return new Receipt(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeviceRegistration registerDeviceForSupport(SupportScope scope, String key, String orderNo, BigInteger itemId,
                                                       String requestedSerial) {
        IdempotencyStore.requireKey(key);
        String serialNumber = requestedSerial.strip().toUpperCase(Locale.ROOT);
        if (orderNo.isBlank() || orderNo.length() > 32 || serialNumber.isBlank()
                || serialNumber.codePointCount(0, serialNumber.length()) > 64
                || serialNumber.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Invalid device registration");
        }

        operators.lockActiveSupport(scope.actorUserId()).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var order = orders.lockOrder(orderNo, scope.customerId())
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        var item = orders.lockItem(order.id(), itemId).orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String owner = "user:" + scope.actorUserId();
        var fields = json.createArrayNode().add(scope.customerId().toString()).add(order.orderNo())
                .add(itemId.toString()).add(serialNumber);
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(owner, REGISTER_DEVICE_OPERATION, key, digest, RegisteredDevice.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new DeviceRegistration(prior.orElseThrow(), true);
        }

        if ("CANCELLED".equals(order.status()) || "CANCELLED".equals(item.status())) {
            throw new Rejected(Reason.DEVICE_REGISTRATION_STATE_CONFLICT);
        }
        if (orders.countRegisteredDevices(itemId) >= item.quantity()) {
            throw new Rejected(Reason.ORDER_ITEM_DEVICE_LIMIT);
        }

        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        try {
            orders.insertDevice(itemId, serialNumber, now);
        } catch (DuplicateKeyException failure) {
            throw new Rejected(Reason.DEVICE_SERIAL_ALREADY_REGISTERED);
        }
        var result = new RegisteredDevice(order.orderNo(), itemId.toString(),
                orders.findDeviceId(serialNumber).toString(), serialNumber);
        idempotency.save(owner, REGISTER_DEVICE_OPERATION, key, digest, 201, result, now);
        return new DeviceRegistration(result, false);
    }

    public record Line(BigInteger productId, int quantity) {
        public Line {
            if (productId == null || productId.signum() <= 0 || productId.bitLength() > 64
                    || quantity < 1 || quantity > 65_535) {
                throw new IllegalArgumentException("Invalid order item");
            }
        }
    }

    public enum Reason {
        FORBIDDEN, RESOURCE_NOT_FOUND, CUSTOMER_INACTIVE, ORDER_PRODUCT_UNAVAILABLE, IDEMPOTENCY_CONFLICT,
        ORDER_RECEIPT_STATE_CONFLICT, INVALID_DELIVERY_TIME, WARRANTY_POLICY_CONFIG_ERROR,
        DEVICE_REGISTRATION_STATE_CONFLICT, ORDER_ITEM_DEVICE_LIMIT, DEVICE_SERIAL_ALREADY_REGISTERED
    }

    public static final class Rejected extends RuntimeException {
        private final Reason reason;

        Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    public record CreatedOrder(String orderNo, String status, Instant placedAt) {}

    public record Creation(CreatedOrder order, boolean replayed) {}

    public record RecordedReceipt(String orderNo, String orderItemId, String itemStatus, String orderStatus,
                                  String deliveredAt, LocalDate signedOn, String warrantyPolicyId) {}

    public record Receipt(RecordedReceipt receipt, boolean replayed) {}

    public record RegisteredDevice(String orderNo, String orderItemId, String deviceInstanceId, String serialNumber) {}

    public record DeviceRegistration(RegisteredDevice device, boolean replayed) {}
}
