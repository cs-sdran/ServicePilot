package com.servicepilot.order;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import com.servicepilot.BusinessTime;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("mysql")
public class OrderQueryService {

    private final OrderQueryMapper orders;

    public OrderQueryService(OrderQueryMapper orders) {
        this.orders = orders;
    }

    OrderPage listForCustomer(BigInteger authorizedCustomerId, OrderListCursor before, int limit) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        var rows = orders.listForCustomer(authorizedCustomerId, before == null ? null : before.placedAtUtc(),
                before == null ? null : before.orderId(), limit + 1);
        var pageRows = rows.subList(0, Math.min(rows.size(), limit));
        var items = pageRows.stream()
                .map(row -> new OrderSummary(row.orderNo(), row.status(), row.placedAtUtc().toInstant(ZoneOffset.UTC)))
                .toList();
        String nextCursor = null;
        if (rows.size() > limit) {
            var last = pageRows.getLast();
            nextCursor = new OrderListCursor(last.placedAtUtc(), last.orderId()).encode();
        }
        return new OrderPage(items, nextCursor);
    }

    public Optional<OrderDetail> findForCustomer(String orderNo, BigInteger authorizedCustomerId) {
        var rows = orders.findForCustomer(orderNo, authorizedCustomerId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        var itemsById = rows.stream()
                .filter(row -> row.orderItemId() != null)
                .collect(Collectors.groupingBy(OrderQueryMapper.Row::orderItemId, LinkedHashMap::new, Collectors.toList()));
        var items = itemsById.values().stream().map(OrderQueryService::toItem).toList();
        var order = rows.getFirst();
        return Optional.of(new OrderDetail(order.orderNo(), order.orderStatus(), items));
    }

    private static OrderItem toItem(List<OrderQueryMapper.Row> rows) {
        var item = rows.getFirst();
        var delivery = item.deliveredAtUtc() == null ? null
                : item.deliveredAtUtc().atOffset(ZoneOffset.UTC).atZoneSameInstant(BusinessTime.SHANGHAI);
        var devices = rows.stream().filter(row -> row.deviceInstanceId() != null)
                .map(row -> new Device(row.deviceInstanceId().toString(), row.serialNumber())).toList();
        return new OrderItem(item.orderItemId().toString(), item.productId().toString(), item.productName(), item.model(),
                item.quantity(), item.itemStatus(),
                delivery == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(delivery),
                delivery == null ? null : delivery.toLocalDate(), devices);
    }

    public record OrderDetail(String orderNo, String status, List<OrderItem> items) {}

    public record OrderPage(List<OrderSummary> items, String nextCursor) {}

    public record OrderSummary(String orderNo, String status, Instant placedAt) {}

    public record OrderItem(String orderItemId, String productId, String productName, String model, int quantity,
                            String status, String deliveredAt, LocalDate signedOn, List<Device> devices) {}

    public record Device(String deviceInstanceId, String serialNumber) {}
}
