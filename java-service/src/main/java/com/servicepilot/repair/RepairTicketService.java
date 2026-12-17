package com.servicepilot.repair;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.support.SupportOperatorMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql")
public class RepairTicketService {

    static final String OPERATION = "CREATE_SUPPORT_REPAIR_TICKET";
    static final String STATUS_OPERATION = "CHANGE_SUPPORT_REPAIR_TICKET_STATUS";
    static final String ARCHIVE_OPERATION = "ARCHIVE_SUPPORT_REPAIR_TICKET";
    private final RepairDeviceMapper devices;
    private final RepairTicketMapper tickets;
    private final SupportOperatorMapper operators;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;

    public RepairTicketService(RepairDeviceMapper devices, RepairTicketMapper tickets, SupportOperatorMapper operators,
                               IdempotencyStore idempotency, ObjectMapper json) {
        this.devices = devices;
        this.tickets = tickets;
        this.operators = operators;
        this.idempotency = idempotency;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketPage listForSupport(BigInteger authenticatedActorUserId, BigInteger authorizedCustomerId,
                                     TicketStatus status, BigInteger beforeId, int limit, boolean archived) {
        requireId(authenticatedActorUserId, "authenticatedActorUserId");
        requireId(authorizedCustomerId, "authorizedCustomerId");
        if (beforeId != null) {
            requireId(beforeId, "cursor");
        }
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }

        operators.findActiveSupport(authenticatedActorUserId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var rows = tickets.listForCustomer(authorizedCustomerId, status, beforeId, limit + 1, archived);
        var items = rows.stream().limit(limit)
                .map(row -> new TicketSummary(row.ticketId().toString(), row.ticketNo(), row.orderNo(),
                        row.orderItemId().toString(), row.deviceInstanceId().toString(), row.status(),
                        row.updatedAtUtc().toInstant(ZoneOffset.UTC)))
                .toList();
        String nextCursor = rows.size() > limit ? items.getLast().ticketId() : null;
        return new TicketPage(items, nextCursor);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketDetails findForSupport(BigInteger authenticatedActorUserId, BigInteger authorizedCustomerId, String ticketNo) {
        requireId(authenticatedActorUserId, "authenticatedActorUserId");
        requireId(authorizedCustomerId, "authorizedCustomerId");
        String normalizedTicketNo = requiredText(ticketNo, 32, "ticketNo");

        operators.findActiveSupport(authenticatedActorUserId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var detail = tickets.findForCustomer(normalizedTicketNo, authorizedCustomerId)
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));
        var actions = tickets.findActions(detail.ticketId()).stream()
                .map(action -> new TicketAction(action.actorUserId().toString(), action.actionCode(), action.fromStatus(),
                        action.toStatus(), action.note(), action.actedAtUtc().toInstant(ZoneOffset.UTC)))
                .toList();

        var archive = detail.archivedAtUtc() == null ? null : new ArchiveAudit(detail.archivedBy().toString(),
                detail.archivedAtUtc().toInstant(ZoneOffset.UTC));
        return new TicketDetails(detail.ticketId().toString(), detail.ticketNo(), detail.orderNo(), detail.orderItemId().toString(),
                detail.deviceInstanceId().toString(), detail.serialNumber(), detail.faultSummary(), detail.recommendation(),
                detail.status(), detail.createdAtUtc().toInstant(ZoneOffset.UTC), detail.updatedAtUtc().toInstant(ZoneOffset.UTC),
                actions, archive);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation createForSupport(BigInteger authenticatedActorUserId, BigInteger authorizedCustomerId,
                                     String idempotencyKey, CreateRequest request) {
        requireId(authenticatedActorUserId, "authenticatedActorUserId");
        requireId(authorizedCustomerId, "authorizedCustomerId");
        Objects.requireNonNull(request, "request");
        IdempotencyStore.requireKey(idempotencyKey);

        operators.lockActiveSupport(authenticatedActorUserId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var device = devices.findForCustomerForShare(request.orderNo(), request.orderItemId(),
                        request.deviceInstanceId(), authorizedCustomerId)
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String scope = "user:" + authenticatedActorUserId;
        var fields = json.createArrayNode().add(authorizedCustomerId.toString()).add(request.orderNo())
                .add(request.orderItemId().toString()).add(request.deviceInstanceId().toString())
                .add(request.faultSummary()).add(request.recommendation());
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(scope, OPERATION, idempotencyKey, digest, Ticket.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new Creation(prior.orElseThrow(), true);
        }

        if (!"SIGNED".equals(device.orderItemStatus())) {
            throw new Rejected(Reason.ORDER_ITEM_NOT_SERVICEABLE);
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime createdAtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String ticketNo = newTicketNumber();
        tickets.insertTicket(ticketNo, device.orderItemId(), device.deviceInstanceId(), request.faultSummary(),
                request.recommendation(), createdAtUtc);
        BigInteger ticketId = tickets.findTicketId(ticketNo);
        tickets.insertCreatedAction(ticketId, authenticatedActorUserId, createdAtUtc);

        var ticket = new Ticket(ticketId.toString(), ticketNo, device.deviceInstanceId().toString(), "OPEN", now);
        idempotency.save(scope, OPERATION, idempotencyKey, digest, 201, ticket, createdAtUtc);
        return new Creation(ticket, false);
    }

    public static String newTicketNumber() {
        return "REP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 28).toUpperCase(Locale.ROOT);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Transition changeStatusForSupport(BigInteger authenticatedActorUserId, BigInteger authorizedCustomerId,
                                             String ticketNo, String idempotencyKey, TransitionRequest request) {
        requireId(authenticatedActorUserId, "authenticatedActorUserId");
        requireId(authorizedCustomerId, "authorizedCustomerId");
        IdempotencyStore.requireKey(idempotencyKey);
        Objects.requireNonNull(request, "request");
        String normalizedTicketNo = requiredText(ticketNo, 32, "ticketNo");

        operators.lockActiveSupport(authenticatedActorUserId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var ticket = tickets.lockForCustomer(normalizedTicketNo, authorizedCustomerId)
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String scope = "user:" + authenticatedActorUserId;
        var fields = json.createArrayNode().add(authorizedCustomerId.toString()).add(ticket.ticketNo())
                .add(request.toStatus().name()).add(request.note());
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(scope, STATUS_OPERATION, idempotencyKey, digest, StatusChange.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new Transition(prior.orElseThrow(), true);
        }

        TicketStatus fromStatus = ticket.status();
        if (!fromStatus.canMoveTo(request.toStatus())) {
            throw new Rejected(Reason.TICKET_STATE_CONFLICT,
                    Map.of("currentStatus", fromStatus.name(), "requestedStatus", request.toStatus().name()));
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime actedAtUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        if (tickets.updateStatus(ticket.ticketId(), fromStatus, request.toStatus(), actedAtUtc) != 1) {
            throw new IllegalStateException("Locked repair ticket status could not be updated");
        }
        tickets.insertStatusChange(ticket.ticketId(), authenticatedActorUserId, fromStatus, request.toStatus(),
                request.note(), actedAtUtc);

        var change = new StatusChange(ticket.ticketId().toString(), ticket.ticketNo(), authenticatedActorUserId.toString(),
                fromStatus, request.toStatus(), request.note(), now);
        idempotency.save(scope, STATUS_OPERATION, idempotencyKey, digest, 200, change, actedAtUtc);
        return new Transition(change, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ArchiveResult archiveForSupport(BigInteger actorId, BigInteger customerId, String ticketNo, String key) {
        requireId(actorId, "actorId");
        requireId(customerId, "customerId");
        IdempotencyStore.requireKey(key);
        String number = requiredText(ticketNo, 32, "ticketNo");
        operators.lockActiveSupport(actorId).orElseThrow(() -> new Rejected(Reason.FORBIDDEN));
        var ticket = tickets.lockForCustomer(number, customerId)
                .orElseThrow(() -> new Rejected(Reason.RESOURCE_NOT_FOUND));

        String scope = "user:" + actorId;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(customerId.toString()).add(ticket.ticketNo()));
        var prior = idempotency.findReplay(scope, ARCHIVE_OPERATION, key, digest, ArchivedTicket.class,
                () -> new Rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (prior.isPresent()) {
            return new ArchiveResult(prior.orElseThrow(), true);
        }
        if (ticket.status() != TicketStatus.CLOSED) {
            throw new Rejected(Reason.TICKET_ARCHIVE_REQUIRES_CLOSED, Map.of("currentStatus", ticket.status().name()));
        }
        if (tickets.isArchived(ticket.ticketId())) {
            throw new Rejected(Reason.TICKET_ALREADY_ARCHIVED);
        }

        Instant archivedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        LocalDateTime now = LocalDateTime.ofInstant(archivedAt, ZoneOffset.UTC);
        tickets.insertArchive(ticket.ticketId(), actorId, now);
        var result = new ArchivedTicket(ticket.ticketId().toString(), ticket.ticketNo(), ticket.status(),
                new ArchiveAudit(actorId.toString(), archivedAt));
        idempotency.save(scope, ARCHIVE_OPERATION, key, digest, 200, result, now);
        return new ArchiveResult(result, false);
    }

    private static void requireId(BigInteger id, String field) {
        if (id == null || id.signum() <= 0 || id.bitLength() > 64) {
            throw new IllegalArgumentException("Invalid " + field);
        }
    }

    private static String requiredText(String value, int limit, String field) {
        String normalized = value == null ? "" : value.strip();
        if (normalized.isEmpty() || normalized.codePointCount(0, normalized.length()) > limit) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return normalized;
    }

    public record CreateRequest(String orderNo, BigInteger orderItemId, BigInteger deviceInstanceId,
                                String faultSummary, String recommendation) {
        public CreateRequest {
            orderNo = requiredText(orderNo, 32, "orderNo");
            requireId(orderItemId, "orderItemId");
            requireId(deviceInstanceId, "deviceInstanceId");
            faultSummary = requiredText(faultSummary, 1000, "faultSummary");
            recommendation = recommendation == null || recommendation.isBlank()
                    ? null : requiredText(recommendation, 2000, "recommendation");
        }
    }

    public record TransitionRequest(TicketStatus toStatus, String note) {
        public TransitionRequest {
            Objects.requireNonNull(toStatus, "toStatus");
            note = note == null || note.isBlank() ? null : requiredText(note, 1000, "note");
        }
    }

    public enum Reason {
        FORBIDDEN, RESOURCE_NOT_FOUND, ORDER_ITEM_NOT_SERVICEABLE, IDEMPOTENCY_CONFLICT, TICKET_STATE_CONFLICT,
        TICKET_ARCHIVE_REQUIRES_CLOSED, TICKET_ALREADY_ARCHIVED
    }

    public static final class Rejected extends RuntimeException {
        private final Reason reason;
        private final Map<String, Object> details;

        Rejected(Reason reason) {
            this(reason, Map.of());
        }

        Rejected(Reason reason, Map<String, Object> details) {
            super(reason.name());
            this.reason = reason;
            this.details = details;
        }

        public Reason reason() {
            return reason;
        }

        public Map<String, Object> details() {
            return details;
        }
    }

    public record Ticket(String ticketId, String ticketNo, String deviceInstanceId, String status, Instant createdAt) {}

    public record Creation(Ticket ticket, boolean replayed) {}

    public record StatusChange(String ticketId, String ticketNo, String actorUserId, TicketStatus fromStatus,
                               TicketStatus toStatus, String note, Instant actedAt) {}

    public record Transition(StatusChange change, boolean replayed) {}

    public record ArchiveAudit(String actorUserId, Instant archivedAt) {}

    public record ArchivedTicket(String ticketId, String ticketNo, TicketStatus status, ArchiveAudit archive) {}

    public record ArchiveResult(ArchivedTicket ticket, boolean replayed) {}

    public record TicketDetails(String ticketId, String ticketNo, String orderNo, String orderItemId,
                                String deviceInstanceId, String serialNumber, String faultSummary, String recommendation,
                                String status, Instant createdAt, Instant updatedAt, List<TicketAction> actions,
                                ArchiveAudit archive) {}

    public record TicketAction(String actorUserId, String actionCode, String fromStatus, String toStatus, String note,
                               Instant actedAt) {}

    public record TicketSummary(String ticketId, String ticketNo, String orderNo, String orderItemId,
                                String deviceInstanceId, TicketStatus status, Instant updatedAt) {}

    public record TicketPage(List<TicketSummary> items, String nextCursor) {}
}
