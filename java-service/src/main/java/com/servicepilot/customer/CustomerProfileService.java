package com.servicepilot.customer;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.idempotency.IdempotencyStore;
import com.servicepilot.support.SupportOperatorMapper;
import com.servicepilot.support.SupportScope;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("mysql & customer-profile-http")
class CustomerProfileService {

    static final String RENAME_OPERATION = "RENAME_SUPPORT_CUSTOMER";
    static final String CHANGE_STATUS_OPERATION = "CHANGE_SUPPORT_CUSTOMER_STATUS";
    private final SupportOperatorMapper operators;
    private final CustomerProfileMapper customers;
    private final IdempotencyStore idempotency;
    private final ObjectMapper json;

    CustomerProfileService(SupportOperatorMapper operators, CustomerProfileMapper customers,
                           IdempotencyStore idempotency, ObjectMapper json) {
        this.operators = operators;
        this.customers = customers;
        this.idempotency = idempotency;
        this.json = json;
    }

    Optional<CustomerProfile> findAuthorizedCustomer(SupportScope scope) {
        if (operators.findActiveSupport(scope.actorUserId()).isEmpty()) {
            throw new Forbidden();
        }
        return customers.findById(scope.customerId()).map(CustomerProfile::from);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ProfileUpdate renameAuthorizedCustomer(SupportScope scope, String key, String requestedName) {
        IdempotencyStore.requireKey(key);
        if (requestedName.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Invalid display name");
        }
        String displayName = requestedName.strip();
        if (displayName.isBlank() || displayName.codePointCount(0, displayName.length()) > 100) {
            throw new IllegalArgumentException("Invalid display name");
        }

        var customer = lockAuthorizedCustomer(scope);
        String owner = "user:" + scope.actorUserId();
        var fields = json.createArrayNode().add(customer.id().toString()).add(displayName);
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(owner, RENAME_OPERATION, key, digest, CustomerProfile.class, Conflict::new);
        if (prior.isPresent()) {
            return new ProfileUpdate(prior.orElseThrow(), true);
        }

        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!displayName.equals(customer.displayName())) {
            customers.rename(customer.id(), displayName, now);
        }
        var result = new CustomerProfile(customer.id().toString(), customer.customerNo(), displayName, customer.status());
        idempotency.save(owner, RENAME_OPERATION, key, digest, 200, result, now);
        return new ProfileUpdate(result, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ProfileUpdate changeAuthorizedCustomerStatus(SupportScope scope, String key, String requestedStatus) {
        IdempotencyStore.requireKey(key);
        String status = CustomerStatus.valueOf(requestedStatus).name();
        var customer = lockAuthorizedCustomer(scope);

        String owner = "user:" + scope.actorUserId();
        var fields = json.createArrayNode().add(customer.id().toString()).add(status);
        byte[] digest = IdempotencyStore.digest(fields);
        var prior = idempotency.findReplay(owner, CHANGE_STATUS_OPERATION, key, digest, CustomerProfile.class, Conflict::new);
        if (prior.isPresent()) {
            return new ProfileUpdate(prior.orElseThrow(), true);
        }

        var now = LocalDateTime.ofInstant(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        if (!status.equals(customer.status())) {
            customers.updateStatus(customer.id(), status, now);
        }
        var result = new CustomerProfile(customer.id().toString(), customer.customerNo(), customer.displayName(), status);
        idempotency.save(owner, CHANGE_STATUS_OPERATION, key, digest, 200, result, now);
        return new ProfileUpdate(result, false);
    }

    private CustomerProfileMapper.Customer lockAuthorizedCustomer(SupportScope scope) {
        operators.lockActiveSupport(scope.actorUserId()).orElseThrow(Forbidden::new);
        return customers.lockById(scope.customerId()).orElseThrow(NotFound::new);
    }

    record CustomerProfile(String customerId, String customerNo, String displayName, String status) {
        static CustomerProfile from(CustomerProfileMapper.Customer customer) {
            return new CustomerProfile(customer.id().toString(), customer.customerNo(), customer.displayName(), customer.status());
        }
    }

    record ProfileUpdate(CustomerProfile profile, boolean replayed) {}

    private enum CustomerStatus { ACTIVE, INACTIVE }

    static final class Forbidden extends RuntimeException {}

    static final class NotFound extends RuntimeException {}

    static final class Conflict extends RuntimeException {}
}
