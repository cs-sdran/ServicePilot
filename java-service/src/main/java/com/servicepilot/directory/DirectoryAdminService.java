package com.servicepilot.directory;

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
@Profile("mysql & directory-admin-http")
class DirectoryAdminService {

    private static final String CREATE_CUSTOMER = "CREATE_DIRECTORY_CUSTOMER";
    private static final String CREATE_EMPLOYEE = "CREATE_DIRECTORY_EMPLOYEE";
    private static final String EMPLOYEE_STATUS = "CHANGE_DIRECTORY_EMPLOYEE_STATUS";
    private final DirectoryAdminMapper directory;
    private final SupportOperatorMapper operators;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;
    private final Set<BigInteger> adminIds;

    DirectoryAdminService(DirectoryAdminMapper directory, SupportOperatorMapper operators,
                          IdempotencyStore idempotency, ObjectMapper json,
                          @Value("${servicepilot.security.directory-admin-ids:}") String configuredIds) {
        this.directory = directory;
        this.operators = operators;
        this.idempotency = idempotency;
        this.json = json;
        adminIds = Arrays.stream(configuredIds.split(",")).map(String::strip).filter(value -> !value.isEmpty())
                .map(value -> BusinessResourceId.parse(value)
                        .orElseThrow(() -> new IllegalArgumentException("Invalid directory admin ID")))
                .collect(Collectors.toUnmodifiableSet());
    }

    DirectoryAdminMapper.CustomerEntry findCustomer(BigInteger actor, String requestedNumber) {
        requireAdmin(actor);
        return directory.findCustomer(customerNumber(requestedNumber)).orElseThrow(() -> rejected(Reason.RESOURCE_NOT_FOUND));
    }

    DirectoryAdminMapper.EmployeeEntry findEmployee(BigInteger actor, String requestedUsername) {
        requireAdmin(actor);
        return directory.findEmployee(username(requestedUsername)).orElseThrow(() -> rejected(Reason.RESOURCE_NOT_FOUND));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult<DirectoryAdminMapper.CustomerEntry> createCustomer(BigInteger actor, String key, String requestedNumber,
                                                                         String requestedName) {
        IdempotencyStore.requireKey(key);
        String number = customerNumber(requestedNumber);
        String name = validText(requestedName, 100);
        lockAdmin(actor);
        String owner = "user:" + actor;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(number).add(name));
        var replay = idempotency.findReplay(owner, CREATE_CUSTOMER, key, digest, DirectoryAdminMapper.CustomerEntry.class,
                () -> rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (replay.isPresent()) {
            return new WriteResult<>(replay.orElseThrow(), true);
        }
        var now = nowUtc();
        try {
            directory.insertCustomer(number, name, now);
        } catch (DuplicateKeyException failure) {
            throw rejected(Reason.CUSTOMER_NUMBER_ALREADY_EXISTS);
        }
        var result = directory.findCustomer(number).orElseThrow();
        idempotency.save(owner, CREATE_CUSTOMER, key, digest, 201, result, now);
        return new WriteResult<>(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult<DirectoryAdminMapper.EmployeeEntry> createEmployee(BigInteger actor, String key, String requestedUsername,
                                                                         String requestedRole) {
        IdempotencyStore.requireKey(key);
        String username = username(requestedUsername);
        String role = StaffRole.valueOf(requestedRole).name();
        lockAdmin(actor);
        String owner = "user:" + actor;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(username).add(role));
        var replay = idempotency.findReplay(owner, CREATE_EMPLOYEE, key, digest, DirectoryAdminMapper.EmployeeEntry.class,
                () -> rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (replay.isPresent()) {
            return new WriteResult<>(replay.orElseThrow(), true);
        }
        var now = nowUtc();
        try {
            directory.insertEmployee(username, role, now);
        } catch (DuplicateKeyException failure) {
            throw rejected(Reason.USERNAME_ALREADY_EXISTS);
        }
        var result = directory.findEmployee(username).orElseThrow();
        idempotency.save(owner, CREATE_EMPLOYEE, key, digest, 201, result, now);
        return new WriteResult<>(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WriteResult<DirectoryAdminMapper.EmployeeEntry> changeEmployeeStatus(BigInteger actor, String key, BigInteger userId,
                                                                                String requestedStatus) {
        IdempotencyStore.requireKey(key);
        String status = AccountStatus.valueOf(requestedStatus).name();
        lockAdmin(actor);
        var employee = directory.lockEmployee(userId).orElseThrow(() -> rejected(Reason.RESOURCE_NOT_FOUND));
        String owner = "user:" + actor;
        byte[] digest = IdempotencyStore.digest(json.createArrayNode().add(userId.toString()).add(status));
        var replay = idempotency.findReplay(owner, EMPLOYEE_STATUS, key, digest, DirectoryAdminMapper.EmployeeEntry.class,
                () -> rejected(Reason.IDEMPOTENCY_CONFLICT));
        if (replay.isPresent()) {
            return new WriteResult<>(replay.orElseThrow(), true);
        }
        if (actor.equals(userId) && "INACTIVE".equals(status)) {
            throw rejected(Reason.SELF_DEACTIVATION_FORBIDDEN);
        }
        var now = nowUtc();
        if (!status.equals(employee.status())) {
            directory.updateEmployeeStatus(userId, status, now);
        }
        var result = new DirectoryAdminMapper.EmployeeEntry(employee.userId(), employee.username(), employee.roleCode(), status);
        idempotency.save(owner, EMPLOYEE_STATUS, key, digest, 200, result, now);
        return new WriteResult<>(result, false);
    }

    private void requireAdmin(BigInteger actor) {
        requireGrant(actor);
        operators.findActiveSupport(actor).orElseThrow(() -> rejected(Reason.FORBIDDEN));
    }

    private void lockAdmin(BigInteger actor) {
        requireGrant(actor);
        operators.lockActiveSupport(actor).orElseThrow(() -> rejected(Reason.FORBIDDEN));
    }

    private void requireGrant(BigInteger actor) {
        if (!adminIds.contains(actor)) {
            throw rejected(Reason.FORBIDDEN);
        }
    }

    private static String customerNumber(String value) {
        return validText(value == null ? "" : value.toUpperCase(Locale.ROOT), 32);
    }

    private static String username(String value) {
        return validText(value == null ? "" : value.toLowerCase(Locale.ROOT), 64);
    }

    private static String validText(String value, int limit) {
        String trimmed = value.strip();
        if (trimmed.isBlank() || trimmed.codePointCount(0, trimmed.length()) > limit
                || value.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Invalid directory field");
        }
        return trimmed;
    }

    private static LocalDateTime nowUtc() {
        return LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static Rejected rejected(Reason reason) {
        return new Rejected(reason);
    }

    enum Reason { FORBIDDEN, RESOURCE_NOT_FOUND, IDEMPOTENCY_CONFLICT, CUSTOMER_NUMBER_ALREADY_EXISTS,
        USERNAME_ALREADY_EXISTS, SELF_DEACTIVATION_FORBIDDEN }

    private enum StaffRole { SUPPORT, SUPERVISOR }
    private enum AccountStatus { ACTIVE, INACTIVE }

    record WriteResult<T>(T entity, boolean replayed) {}

    static final class Rejected extends RuntimeException {
        private final Reason reason;

        Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        Reason reason() { return reason; }
    }
}
