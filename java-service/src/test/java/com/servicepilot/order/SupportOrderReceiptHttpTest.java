package com.servicepilot.order;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
@ActiveProfiles({"mysql", "order-write-http", "order-http", "warranty-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class SupportOrderReceiptHttpTest {

    private static final String SUPPORT_ISSUER = "https://servicepilot.test/support-issuer";
    private static final String CUSTOMER_ISSUER = "https://servicepilot.test/customer-issuer";
    private static final TestJwtIssuer SUPPORT_TOKENS = new TestJwtIssuer(SUPPORT_ISSUER);
    private static final TestJwtIssuer CUSTOMER_TOKENS = new TestJwtIssuer(CUSTOMER_ISSUER);
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String RECEIVED_AT = "2025-12-31T16:00:00Z";

    private final String orderNo = "SP-R-" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
    private final String key = "order-receipt-it-" + UUID.randomUUID();

    @Autowired
    private TestRestTemplate client;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String supportKey = SUPPORT_TOKENS.publicKeyLocation();
        String customerKey = CUSTOMER_TOKENS.publicKeyLocation();
        registry.add("servicepilot.security.support-public-key", () -> supportKey);
        registry.add("servicepilot.security.support-issuer", () -> SUPPORT_ISSUER);
        registry.add("servicepilot.security.customer-public-key", () -> customerKey);
        registry.add("servicepilot.security.customer-issuer", () -> CUSTOMER_ISSUER);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_WRITE_IT_URL"));
    }

    @AfterEach
    void removeTestData() {
        jdbc.update("DELETE FROM order_item WHERE order_id = (SELECT id FROM orders WHERE order_no = ?)", orderNo);
        jdbc.update("DELETE FROM orders WHERE order_no = ?", orderNo);
        jdbc.update("DELETE FROM idempotency_record WHERE operation = ? AND idempotency_key LIKE CONCAT(?, '%')",
                OrderWriteService.RECEIPT_OPERATION, key);
    }

    @Test
    void bindsThePolicyAtTheShanghaiDateBoundaryAndUpdatesTheWholeOrder() {
        var items = seedOrder(81, 82);
        String token = supportToken("7201", "7001");
        var first = receive(orderNo, items[0], token, key, Map.of("deliveredAt", RECEIVED_AT));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        var receipt = first.getBody();
        assertThat(receipt.path("orderItemId").asText()).isEqualTo(items[0]);
        assertThat(receipt.path("itemStatus").asText()).isEqualTo("SIGNED");
        assertThat(receipt.path("orderStatus").asText()).isEqualTo("PARTIALLY_SIGNED");
        assertThat(receipt.path("signedOn").asText()).isEqualTo("2026-01-01");
        assertThat(receipt.path("deliveredAt").asText()).isEqualTo("2026-01-01T00:00:00+08:00");
        assertThat(receipt.path("warrantyPolicyId").asText()).isEqualTo("8102");
        assertThat(detail().path("items").get(1).path("status").asText()).isEqualTo("PENDING_SIGNATURE");
        assertThat(warranty(items[0]).path("rule").path("version").asInt()).isEqualTo(2);

        var second = receive(orderNo, items[1], token, key + "-second", Map.of("deliveredAt", RECEIVED_AT));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().path("orderStatus").asText()).isEqualTo("SIGNED");
        assertThat(second.getBody().path("warrantyPolicyId").isNull()).isTrue();
        assertThat(warranty(items[1]).path("reasonCode").asText()).isEqualTo("WARRANTY_RULE_UNAVAILABLE");

        var replay = receive(orderNo, items[0], token, key, Map.of("deliveredAt", "2026-01-01T00:00:00+08:00"));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(receipt);
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(detail().path("status").asText()).isEqualTo("SIGNED");
        assertThat(savedReceipts()).isEqualTo(2);
    }

    @Test
    void validatesIdentityOrderItemAndDeliveryTimestamp() {
        String item = seedOrder(81)[0];
        var request = Map.of("deliveredAt", RECEIVED_AT);
        String token = supportToken("7201", "7001");
        assertError(receive(orderNo, item, customerToken(), key, request), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(receive(orderNo, item, supportToken("7204", "7001"), key, request), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(receive(orderNo, item, supportToken("7201", "7002"), key, request), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(receive(orderNo, "4203", token, key, request), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(receive(orderNo, "invalid", token, key, request), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(receive(orderNo, item, token, null, request), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", "2025-02-30T00:00:00Z")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", "2025-12-31T16:00:00")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", RECEIVED_AT, "quantity", 1)),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", "2025-12-01T00:00:00Z")),
                HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DELIVERY_TIME");
        String tomorrow = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS).toString();
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", tomorrow)),
                HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DELIVERY_TIME");
        assertThat(detail().path("status").asText()).isEqualTo("PLACED");
        assertThat(savedReceipts()).isZero();
    }

    @Test
    void rejectsAChangedRetryOrAnAttemptToSignAgainWithANewKey() {
        String item = seedOrder(81)[0];
        var request = Map.of("deliveredAt", RECEIVED_AT);
        String token = supportToken("7201", "7001");
        assertThat(receive(orderNo, item, token, key, request).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertError(receive(orderNo, item, token, key, Map.of("deliveredAt", "2025-12-31T17:00:00Z")),
                HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertError(receive(orderNo, item, token, key + "-new", request), HttpStatus.CONFLICT, "ORDER_RECEIPT_STATE_CONFLICT");
        assertError(receive("SP2025121101", "4204", token, key + "-cancelled", request),
                HttpStatus.CONFLICT, "ORDER_RECEIPT_STATE_CONFLICT");
        assertThat(savedReceipts()).isEqualTo(1);
    }

    @Test
    void leavesOrderPendingWhenTwoPolicyVersionsMatch() {
        String item = seedOrder(84)[0];
        var response = receive(orderNo, item, supportToken("7201", "7001"), key, Map.of("deliveredAt", RECEIVED_AT));
        assertError(response, HttpStatus.UNPROCESSABLE_ENTITY, "WARRANTY_POLICY_CONFIG_ERROR");
        assertThat(response.getBody().path("details").path("reasonCode").asText()).isEqualTo("POLICY_AMBIGUOUS");
        assertThat(detail().path("status").asText()).isEqualTo("PLACED");
        var unchanged = detail().path("items").get(0);
        assertThat(unchanged.path("status").asText()).isEqualTo("PENDING_SIGNATURE");
        assertThat(unchanged.path("deliveredAt").isNull()).isTrue();
        assertThat(savedReceipts()).isZero();
    }

    @Test
    void concurrentReceiptsOfDifferentItemsStillReachFullySigned() throws Exception {
        var items = seedOrder(81, 82);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var request = Map.of("deliveredAt", RECEIVED_AT);
        String firstToken = supportToken("7201", "7001");
        String secondToken = supportToken("7205", "7001");
        try {
            var first = pool.submit(() -> {
                start.await();
                return receive(orderNo, items[0], firstToken, key, request);
            });
            var second = pool.submit(() -> {
                start.await();
                return receive(orderNo, items[1], secondToken, key + "-second", request);
            });
            start.countDown();
            var a = first.get(12, TimeUnit.SECONDS);
            var b = second.get(12, TimeUnit.SECONDS);
            assertThat(a.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(b.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(new String[]{a.getBody().path("orderStatus").asText(), b.getBody().path("orderStatus").asText()})
                    .containsExactlyInAnyOrder("PARTIALLY_SIGNED", "SIGNED");
            assertThat(detail().path("status").asText()).isEqualTo("SIGNED");
            assertThat(savedReceipts()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    private String[] seedOrder(int... products) {
        jdbc.update("""
                INSERT INTO orders (order_no, customer_id, status, placed_at, updated_at)
                VALUES (?, 7001, 'PLACED', '2025-12-08 00:00:00', '2025-12-08 00:00:00')
                """, orderNo);
        BigInteger orderId = jdbc.queryForObject("SELECT id FROM orders WHERE order_no = ?", BigInteger.class, orderNo);
        for (int i = 0; i < products.length; i++) {
            jdbc.update("""
                    INSERT INTO order_item (order_id, line_no, product_id, product_name_snapshot, model_snapshot,
                                           quantity, status, updated_at)
                    SELECT ?, ?, id, name, model, 2, 'PENDING_SIGNATURE', '2025-12-08 00:00:00'
                    FROM product WHERE id = ?
                    """, orderId, i + 1, products[i]);
        }
        return jdbc.queryForList("SELECT CAST(id AS CHAR) FROM order_item WHERE order_id = ? ORDER BY line_no",
                String.class, orderId).toArray(String[]::new);
    }

    private int savedReceipts() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE operation = ? AND idempotency_key LIKE CONCAT(?, '%')",
                Integer.class, OrderWriteService.RECEIPT_OPERATION, key);
    }

    private ResponseEntity<JsonNode> receive(String number, String item, String token, String idempotencyKey, Object body) {
        var headers = headers(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(SupportOrderController.RECEIPT_PATH, HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class, number, item);
    }

    private JsonNode detail() {
        var result = client.exchange(CustomerOrderController.PATH, HttpMethod.GET,
                new HttpEntity<>(headers(customerToken())), JsonNode.class, orderNo);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        return result.getBody();
    }

    private JsonNode warranty(String itemId) {
        var result = client.exchange("/api/v1/orders/{orderNo}/items/{itemId}/warranty", HttpMethod.GET,
                new HttpEntity<>(headers(customerToken())), JsonNode.class, orderNo, itemId);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        return result.getBody();
    }

    private static HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.set("traceparent", "00-" + TRACE_ID + "-00f067aa0ba902b7-01");
        headers.setBearerAuth(token);
        return headers;
    }

    private static String supportToken(String actorId, String customerId) {
        return SUPPORT_TOKENS.issue(SupportCredentials.AUDIENCE, actorId, Map.of("customer_id", customerId));
    }

    private static String customerToken() {
        return CUSTOMER_TOKENS.issue("servicepilot-customer", "7001", Map.of());
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }

    @Test
    void rejectsImpossibleLeapDay() {
        assertError(receive(orderNo, seedOrder(81)[0], supportToken("7201","7001"), key, Map.of("deliveredAt", "2025-02-29T10:00:00Z")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
