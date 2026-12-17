package com.servicepilot.repair;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.support.SupportCredentials;
import com.servicepilot.testing.TestJwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles({"mysql", "warranty-http", "repair-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_TICKET_CREATION_IT_URL", matches = "jdbc:mysql:.*")
class RepairTicketHttpTest {

    private static final String SUPPORT_ISSUER_NAME = "https://servicepilot.test/support-issuer";
    private static final String CUSTOMER_ISSUER_NAME = "https://servicepilot.test/customer-issuer";
    private static final TestJwtIssuer SUPPORT_ISSUER = new TestJwtIssuer(SUPPORT_ISSUER_NAME);
    private static final TestJwtIssuer CUSTOMER_ISSUER = new TestJwtIssuer(CUSTOMER_ISSUER_NAME);
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

    private final String key = "repair-http-it-" + UUID.randomUUID();
    private final String fault = "建单 HTTP 测试 " + key;

    @Autowired
    private TestRestTemplate client;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String supportKey = SUPPORT_ISSUER.publicKeyLocation();
        String customerKey = CUSTOMER_ISSUER.publicKeyLocation();
        registry.add("servicepilot.security.support-public-key", () -> supportKey);
        registry.add("servicepilot.security.support-issuer", () -> SUPPORT_ISSUER_NAME);
        registry.add("servicepilot.security.customer-public-key", () -> customerKey);
        registry.add("servicepilot.security.customer-issuer", () -> CUSTOMER_ISSUER_NAME);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_TICKET_CREATION_IT_URL"));
    }

    @AfterEach
    void removeThisTestsRows() {
        jdbc.update("""
                DELETE audit FROM ticket_action AS audit JOIN after_sales_ticket AS ticket ON audit.ticket_id = ticket.id
                WHERE ticket.fault_summary = ?
                """, fault);
        jdbc.update("""
                DELETE a FROM ticket_archive a JOIN after_sales_ticket t ON a.ticket_id = t.id WHERE t.fault_summary = ?
                """, fault);
        jdbc.update("DELETE FROM idempotency_record WHERE operation IN (?, ?, ?) AND idempotency_key LIKE CONCAT(?, '%')",
                RepairTicketService.OPERATION, RepairTicketService.STATUS_OPERATION, RepairTicketService.ARCHIVE_OPERATION, key);
        jdbc.update("DELETE FROM after_sales_ticket WHERE fault_summary = ?", fault);
    }

    @Test
    void createsAndReplaysWithTheSameStatusBodyAndTicketNumber() {
        String token = supportToken("7201", "7001");
        var created = post(token, key, body());
        var replay = post(token, key, body());

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(created.getHeaders().containsKey("Idempotency-Replayed")).isFalse();
        assertThat(created.getBody().path("ticketNo").asText()).startsWith("REP-");
        assertThat(created.getBody().path("ticketId").isTextual()).isTrue();
        assertThat(created.getBody().path("deviceInstanceId").asText()).isEqualTo("6102");
        assertThat(created.getBody().path("status").asText()).isEqualTo("OPEN");
        assertThat(created.getBody().path("createdAt").asText()).endsWith("Z");
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(created.getBody());
        assertTicketCount(1);
    }

    @Test
    void readsTheCreatedTicketAndItsActionHistory() {
        String token = supportToken("7201", "7001");
        var created = post(token, key, body());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var ticket = created.getBody();

        var response = get(ticket.path("ticketNo").asText(), token);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        var detail = response.getBody();
        assertThat(detail.path("ticketId")).isEqualTo(ticket.path("ticketId"));
        assertThat(detail.path("ticketNo")).isEqualTo(ticket.path("ticketNo"));
        assertThat(detail.path("orderNo").asText()).isEqualTo("SP2025120901");
        assertThat(detail.path("orderItemId").asText()).isEqualTo("4201");
        assertThat(detail.path("deviceInstanceId").asText()).isEqualTo("6102");
        assertThat(detail.path("serialNumber").asText()).isEqualTo("SP-DEMO-014-B");
        assertThat(detail.path("faultSummary").asText()).isEqualTo(fault);
        assertThat(detail.path("recommendation").asText()).isEqualTo("检查适配器");
        assertThat(detail.path("status").asText()).isEqualTo("OPEN");
        assertThat(detail.path("createdAt")).isEqualTo(ticket.path("createdAt"));
        assertThat(detail.path("updatedAt")).isEqualTo(ticket.path("createdAt"));

        var actions = detail.path("actions");
        assertThat(actions.isArray()).isTrue();
        assertThat(actions.size()).isEqualTo(1);
        var action = actions.get(0);
        assertThat(action.path("actorUserId").asText()).isEqualTo("7201");
        assertThat(action.path("actionCode").asText()).isEqualTo("CREATED");
        assertThat(action.path("fromStatus").isNull()).isTrue();
        assertThat(action.path("toStatus").asText()).isEqualTo("OPEN");
        assertThat(action.path("note").isNull()).isTrue();
        assertThat(action.path("actedAt")).isEqualTo(ticket.path("createdAt"));
        assertThat(get(ticket.path("ticketNo").asText(), token).getBody()).isEqualTo(detail);
        assertTicketCount(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ticket_action AS audit JOIN after_sales_ticket AS ticket ON audit.ticket_id = ticket.id
                WHERE ticket.fault_summary = ?
                """, Integer.class, fault)).isEqualTo(1);
    }

    @Test
    void returnsTheSameNotFoundForAHiddenOrMissingTicket() {
        var created = post(supportToken("7201", "7001"), key, body());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String outsideScopeToken = supportToken("7201", "7002");
        var outsideScope = get(created.getBody().path("ticketNo").asText(), outsideScopeToken);
        var missing = get("REP-MISSING-0001", outsideScopeToken);

        assertError(outsideScope, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(missing, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertThat(outsideScope.getBody()).isEqualTo(missing.getBody());
    }

    @Test
    void requiresAValidSupportTokenAndActiveRoleToReadTickets() {
        var created = post(supportToken("7201", "7001"), key, body());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String ticketNo = created.getBody().path("ticketNo").asText();

        assertError(get(ticketNo, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(get(ticketNo, customerToken()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(get(ticketNo, supportToken("7203", "7001")), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(get(ticketNo, supportToken("7204", "7001")), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @Test
    void rejectsAnOversizedTicketNumber() {
        assertError(get("A".repeat(33), supportToken("7201", "7001")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

    @Test
    void returnsConflictWhenTheSameKeyHasDifferentContent() {
        String token = supportToken("7201", "7001");
        assertThat(post(token, key, body()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var changed = body();
        changed.put("recommendation", "更换适配器后再测");

        assertError(post(token, key, changed), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertTicketCount(1);
    }

    @Test
    void validatesIdempotencyHeadersAndStrictWriteFields() {
        String token = supportToken("7201", "7001");
        assertError(post(token, null, body()), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(post(token, "bad/key", body()), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        var numericId = body();
        numericId.put("orderItemId", 4201);
        assertError(post(token, key, numericId), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        var unsupported = body();
        unsupported.put("customerId", "7001");
        assertError(post(token, key, unsupported), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(post(token, key, "{"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertTicketCount(0);
    }

    @Test
    void requiresASupportTokenWithASignedCustomerScope() {
        assertError(post(null, key, body()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(post(customerToken(), key, body()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        String wrongAudience = SUPPORT_ISSUER.issue("servicepilot-customer", "7201", Map.of("customer_id", "7001"));
        assertError(post(wrongAudience, key, body()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        String missingScope = SUPPORT_ISSUER.issue(SupportCredentials.AUDIENCE, "7201", Map.of());
        assertError(post(missingScope, key, body()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        String numericScope = SUPPORT_ISSUER.issue(SupportCredentials.AUDIENCE, "7201",
                Map.of("customer_id", 7001));
        assertError(post(numericScope, key, body()), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertTicketCount(0);
    }

    @Test
    void checksTheDatabaseRoleAndSignedCustomerScope() {
        assertError(post(supportToken("7203", "7001"), key, body()), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(post(supportToken("7204", "7001"), key, body()), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(post(supportToken("7201", "7002"), key, body()), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        var wrongDevice = body();
        wrongDevice.put("deviceInstanceId", "6103");
        assertError(post(supportToken("7201", "7001"), key, wrongDevice), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertTicketCount(0);
    }

    @Test
    void mapsInvalidOrderStateAndHidesPersistenceDetails() {
        var cancelled = body();
        cancelled.put("orderNo", "SP2025121101");
        cancelled.put("orderItemId", "4204");
        cancelled.put("deviceInstanceId", "6104");
        var unserviceable = post(supportToken("7201", "7001"), key, cancelled);
        assertError(unserviceable, HttpStatus.UNPROCESSABLE_ENTITY, "ORDER_ITEM_NOT_SERVICEABLE");
        assertThat(unserviceable.getBody().path("details").path("reasonCode").asText()).isEqualTo("ITEM_NOT_SIGNED");

        var rolledBack = post(supportToken("7202", "7001"), key, body());
        assertError(rolledBack, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        assertThat(rolledBack.getBody().toString()).doesNotContain("Fixture", "ticket_action");
        assertTicketCount(0);
    }

    @Test
    void warrantyKeepsItsOwnAuthenticationWhenBothEndpointsAreEnabled() {
        String path = "/api/v1/orders/SP2025120901/items/4201/warranty";
        var customerHeaders = headers(customerToken());
        var warranty = client.exchange(path, HttpMethod.GET, new HttpEntity<>(customerHeaders), JsonNode.class);
        assertThat(warranty.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(warranty.getBody().path("orderItemId").asText()).isEqualTo("4201");

        var supportHeaders = headers(supportToken("7201", "7001"));
        assertError(client.exchange(path, HttpMethod.GET, new HttpEntity<>(supportHeaders), JsonNode.class),
                HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }

    @Test
    void advancesEachStateAndReplaysOldChangesWithoutChangingTheCurrentState() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);
        var start = Map.of("toStatus", "IN_PROGRESS", "note", "开始检查电源");

        var started = transition(ticketNo, token, key, start);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(started.getBody().path("fromStatus").asText()).isEqualTo("OPEN");
        assertThat(started.getBody().path("toStatus").asText()).isEqualTo("IN_PROGRESS");
        assertThat(started.getBody().path("actorUserId").asText()).isEqualTo("7201");
        assertThat(started.getBody().path("note").asText()).isEqualTo("开始检查电源");
        assertThat(started.getBody().path("actedAt").asText()).endsWith("Z");
        assertThat(transition(ticketNo, token, key + "-resolve", Map.of("toStatus", "RESOLVED")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(transition(ticketNo, token, key + "-close", Map.of("toStatus", "CLOSED")).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        var replay = transition(ticketNo, token, key, start);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(started.getBody());
        assertError(transition(ticketNo, token, key, Map.of("toStatus", "IN_PROGRESS", "note", "另一份记录")),
                HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertError(transition(ticketNo, token, key + "-reopen", Map.of("toStatus", "OPEN")),
                HttpStatus.CONFLICT, "TICKET_STATE_CONFLICT");

        var detail = get(ticketNo, token).getBody();
        assertThat(detail.path("status").asText()).isEqualTo("CLOSED");
        var history = detail.path("actions");
        assertThat(history.size()).isEqualTo(4);
        assertThat(history.get(1).path("actionCode").asText()).isEqualTo("STATUS_CHANGED");
        assertThat(history.get(1).path("actedAt")).isEqualTo(started.getBody().path("actedAt"));
        assertThat(history.get(2).path("toStatus").asText()).isEqualTo("RESOLVED");
        assertThat(history.get(3).path("toStatus").asText()).isEqualTo("CLOSED");
        assertThat(detail.path("updatedAt")).isEqualTo(history.get(3).path("actedAt"));
    }

    @Test
    void rejectsSkippedStatesAndInvalidRequests() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);

        var skipped = transition(ticketNo, token, key + "-skip", Map.of("toStatus", "RESOLVED"));
        assertError(skipped, HttpStatus.CONFLICT, "TICKET_STATE_CONFLICT");
        assertThat(skipped.getBody().path("details").path("currentStatus").asText()).isEqualTo("OPEN");
        assertThat(skipped.getBody().path("details").path("requestedStatus").asText()).isEqualTo("RESOLVED");
        assertError(transition(ticketNo, token, null, Map.of("toStatus", "IN_PROGRESS")),
                HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(transition(ticketNo, token, key, Map.of("toStatus", "in_progress")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(transition(ticketNo, token, key, Map.of("toStatus", "IN_PROGRESS", "fromStatus", "OPEN")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(transition(ticketNo, token, key, Map.of("toStatus", "IN_PROGRESS", "note", "a".repeat(1001))),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertOpenWithOnlyCreation(ticketNo, token);
    }

    @Test
    void archivesClosedTicketsAndPreservesDetailsAndActions() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);
        for (String status : List.of("IN_PROGRESS", "RESOLVED", "CLOSED")) {
            assertThat(transition(ticketNo, token, key + "-" + status, Map.of("toStatus", status)).getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        var first = archive(ticketNo, token, key, Map.of());
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("status").textValue()).isEqualTo("CLOSED");
        assertThat(first.getBody().path("archive").path("actorUserId").textValue()).isEqualTo("7201");
        assertThat(first.getBody().path("archive").path("archivedAt").textValue()).endsWith("Z");
        assertThat(ticketNumbers(list(token, "").getBody())).doesNotContain(ticketNo);
        assertThat(ticketNumbers(list(token, "?archived=true&status=CLOSED").getBody())).contains(ticketNo);
        assertThat(ticketNumbers(list(supportToken("7201", "7002"), "?archived=true").getBody())).doesNotContain(ticketNo);

        var detail = get(ticketNo, token).getBody();
        assertThat(detail.path("actions").size()).isEqualTo(4);
        assertThat(detail.path("archive")).isEqualTo(first.getBody().path("archive"));
        var replay = archive(ticketNo, token, key, null);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertError(archive(ticketNo, token, key + "-new", null), HttpStatus.CONFLICT, "TICKET_ALREADY_ARCHIVED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ticket_archive a JOIN after_sales_ticket t ON a.ticket_id = t.id WHERE t.ticket_no = ?
                """, Integer.class, ticketNo)).isEqualTo(1);
    }

    @Test
    void rejectsOpenTicketArchivesAndRequestsOutsideTheCustomerScope() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);
        assertError(archive(ticketNo, token, key, null), HttpStatus.CONFLICT, "TICKET_ARCHIVE_REQUIRES_CLOSED");
        assertError(archive(ticketNo, supportToken("7201", "7002"), key, null),
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(archive(ticketNo, customerToken(), key, null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(archive(ticketNo, token, null, null), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(archive(ticketNo, token, key, Map.of("status", "CLOSED")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(list(token, "?archived=all"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(get(ticketNo, token).getBody().path("archive").isNull()).isTrue();
    }

    @Test
    void requiresSupportRoleAndCustomerScopeBeforeUpdating() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);
        var change = Map.of("toStatus", "IN_PROGRESS");

        assertError(transition(ticketNo, customerToken(), key, change), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(transition(ticketNo, supportToken("7203", "7001"), key, change), HttpStatus.FORBIDDEN, "FORBIDDEN");
        var outsideScope = transition(ticketNo, supportToken("7201", "7002"), key, change);
        assertError(outsideScope, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertThat(outsideScope.getBody().path("message").asText()).isEqualTo("工单不可访问");
        assertOpenWithOnlyCreation(ticketNo, token);
    }

    @Test
    void letsOnlyOneOfTwoOperatorsApplyTheSameTransition() throws Exception {
        String firstToken = supportToken("7201", "7001");
        String secondToken = supportToken("7205", "7001");
        String ticketNo = createTicket(firstToken);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                return transition(ticketNo, firstToken, key + "-first", Map.of("toStatus", "IN_PROGRESS"));
            });
            var second = pool.submit(() -> {
                start.await();
                return transition(ticketNo, secondToken, key + "-second", Map.of("toStatus", "IN_PROGRESS"));
            });
            start.countDown();
            var firstResponse = first.get(12, TimeUnit.SECONDS);
            var secondResponse = second.get(12, TimeUnit.SECONDS);

            assertThat(new int[]{firstResponse.getStatusCode().value(), secondResponse.getStatusCode().value()})
                    .containsExactlyInAnyOrder(200, 409);
            var rejected = firstResponse.getStatusCode().value() == 409 ? firstResponse : secondResponse;
            assertError(rejected, HttpStatus.CONFLICT, "TICKET_STATE_CONFLICT");
            var detail = get(ticketNo, firstToken).getBody();
            assertThat(detail.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(detail.path("actions").size()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rollsBackWhenTheStatusChangeAuditWriteFails() {
        String token = supportToken("7201", "7001");
        String ticketNo = createTicket(token);
        var response = transition(ticketNo, supportToken("7202", "7001"), key, Map.of("toStatus", "IN_PROGRESS"));

        assertError(response, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        assertOpenWithOnlyCreation(ticketNo, token);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE operation = ? AND idempotency_key = ?",
                Integer.class, RepairTicketService.STATUS_OPERATION, key)).isZero();
    }

    @Test
    void paginatesByDescendingIdEvenWhenANewerTicketIsCreatedBetweenPages() {
        String token = supportToken("7201", "7001");
        String older = createTicket(token);
        String newer = createTicket(token, "-second", body());

        var first = list(token, "?limit=1");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        var firstPage = first.getBody();
        assertThat(ticketNumbers(firstPage)).containsExactly(newer);
        String cursor = firstPage.path("nextCursor").asText();
        assertThat(cursor).isEqualTo(firstPage.path("items").get(0).path("ticketId").asText());

        createTicket(token, "-third", body());
        assertThat(ticketNumbers(list(token, "?limit=1&cursor=" + cursor).getBody())).containsExactly(older);
        var empty = list(token, "?limit=1&cursor=1").getBody();
        assertThat(ticketNumbers(empty)).isEmpty();
        assertThat(empty.path("nextCursor").isNull()).isTrue();
    }

    @Test
    void filtersByStatusWithinTheSignedCustomerScope() {
        String firstToken = supportToken("7201", "7001");
        String secondToken = supportToken("7201", "7002");
        String open = createTicket(firstToken);
        String inProgress = createTicket(firstToken, "-second", body());
        assertThat(transition(inProgress, firstToken, key + "-start", Map.of("toStatus", "IN_PROGRESS")).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        var otherBody = body();
        otherBody.put("orderNo", "SP2025121102");
        otherBody.put("orderItemId", "4205");
        otherBody.put("deviceInstanceId", "6105");
        String otherTicket = createTicket(secondToken, "-other", otherBody);

        var firstOpen = list(firstToken, "?status=OPEN");
        assertThat(firstOpen.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ticketNumbers(firstOpen.getBody())).contains(open).doesNotContain(otherTicket, inProgress);
        assertThat(ticketNumbers(list(firstToken, "?status=IN_PROGRESS").getBody())).contains(inProgress).doesNotContain(open);
        var secondOpen = list(secondToken, "?status=OPEN");
        assertThat(ticketNumbers(secondOpen.getBody())).contains(otherTicket).doesNotContain(open, inProgress);
        var summary = secondOpen.getBody().path("items").get(0);
        assertThat(summary.path("status").asText()).isEqualTo("OPEN");
        assertThat(summary.path("orderNo").asText()).isEqualTo("SP2025121102");
        assertThat(summary.path("orderItemId").asText()).isEqualTo("4205");
        assertThat(summary.path("deviceInstanceId").asText()).isEqualTo("6105");
        assertThat(summary.path("updatedAt").asText()).endsWith("Z");
    }

    @Test
    void requiresActiveSupportToListTickets() {
        assertError(list(null, ""), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(list(customerToken(), ""), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(list(supportToken("7203", "7001"), ""), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(list(supportToken("7204", "7001"), ""), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @Test
    void validatesTicketListParameters() {
        String token = supportToken("7201", "7001");
        for (String query : List.of("?limit=0", "?limit=101", "?limit=abc", "?cursor=0",
                "?cursor=18446744073709551616", "?cursor=bad", "?status=UNKNOWN")) {
            assertError(list(token, query), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        }
    }

    private String createTicket(String token) {
        return createTicket(token, "", body());
    }

    private String createTicket(String token, String keySuffix, Object request) {
        var created = post(token, key + keySuffix, request);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return created.getBody().path("ticketNo").asText();
    }

    private ResponseEntity<JsonNode> list(String token, String query) {
        var headers = headers(token);
        headers.set("X-Customer-Id", "7001");
        return client.exchange(RepairTicketController.PATH + query, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private static List<String> ticketNumbers(JsonNode page) {
        return StreamSupport.stream(page.path("items").spliterator(), false)
                .map(item -> item.path("ticketNo").asText()).toList();
    }

    private void assertOpenWithOnlyCreation(String ticketNo, String token) {
        var detail = get(ticketNo, token).getBody();
        assertThat(detail.path("status").asText()).isEqualTo("OPEN");
        assertThat(detail.path("actions").size()).isEqualTo(1);
        assertThat(detail.path("actions").get(0).path("actionCode").asText()).isEqualTo("CREATED");
    }

    private ResponseEntity<JsonNode> transition(String ticketNo, String token, String idempotencyKey, Object body) {
        var headers = headers(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Customer-Id", "7001");
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(RepairTicketController.TRANSITION_PATH, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class, ticketNo);
    }

    private ResponseEntity<JsonNode> archive(String ticketNo, String token, String idempotencyKey, Object body) {
        var headers = headers(token);
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(RepairTicketController.ARCHIVE_PATH, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class, ticketNo);
    }

    private ResponseEntity<JsonNode> post(String token, String idempotencyKey, Object body) {
        var headers = headers(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Customer-Id", "7001");
        headers.set("X-Actor-User-Id", "7201");
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(RepairTicketController.PATH, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String ticketNo, String token) {
        var headers = headers(token);
        headers.set("X-Customer-Id", "7001");
        return client.exchange(RepairTicketController.DETAIL_PATH, HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class, ticketNo);
    }

    private static HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.set("traceparent", TRACEPARENT);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    private Map<String, Object> body() {
        return new HashMap<>(Map.of("orderNo", "SP2025120901", "orderItemId", "4201", "deviceInstanceId", "6102",
                "faultSummary", fault, "recommendation", "检查适配器"));
    }

    private static String supportToken(String actorId, String customerId) {
        return SUPPORT_ISSUER.issue(SupportCredentials.AUDIENCE, actorId, Map.of("customer_id", customerId));
    }

    private static String customerToken() {
        return CUSTOMER_ISSUER.issue("servicepilot-customer", "7001", Map.of());
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(response.getBody().path("traceId").asText()).isEqualTo(TRACE_ID);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }

    private void assertTicketCount(int expected) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM after_sales_ticket WHERE fault_summary = ?",
                Integer.class, fault)).isEqualTo(expected);
    }

    @Test
    void rejectsNonBooleanArchiveFilter() {
        assertError(list(supportToken("7201","7001"), "?archived=2"),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
