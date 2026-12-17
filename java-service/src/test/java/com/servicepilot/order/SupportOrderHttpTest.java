package com.servicepilot.order;

import java.io.IOException;
import java.util.List;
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
@ActiveProfiles({"mysql", "order-write-http", "order-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class SupportOrderHttpTest {

    private static final String SUPPORT_ISSUER = "https://servicepilot.test/support-issuer";
    private static final String CUSTOMER_ISSUER = "https://servicepilot.test/customer-issuer";
    private static final TestJwtIssuer SUPPORT_TOKENS = new TestJwtIssuer(SUPPORT_ISSUER);
    private static final TestJwtIssuer CUSTOMER_TOKENS = new TestJwtIssuer(CUSTOMER_ISSUER);
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    private final String key = "order-http-it-" + UUID.randomUUID();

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
    void removeThisTestsRows() {
        var orderNumbers = jdbc.queryForList("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(response_json, '$.orderNo'))
                FROM idempotency_record WHERE operation = ? AND idempotency_key = ?
                """, String.class, OrderWriteService.OPERATION, key);
        for (String orderNo : orderNumbers) {
            jdbc.update("DELETE FROM order_item WHERE order_id = (SELECT id FROM orders WHERE order_no = ?)", orderNo);
            jdbc.update("DELETE FROM orders WHERE order_no = ?", orderNo);
        }
        jdbc.update("DELETE FROM idempotency_record WHERE operation = ? AND idempotency_key = ?", OrderWriteService.OPERATION, key);
    }

    @Test
    void createsOneOrderWithProductSnapshotsAndReplaysTheOriginalResponse() {
        var request = order(line("82", 3), line("81", 2), line("81", 1));
        String token = supportToken("7201", "7001");
        var created = post(token, key, request);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(created.getBody().path("status").asText()).isEqualTo("PLACED");
        assertThat(created.getBody().path("placedAt").asText()).endsWith("Z");
        String orderNo = created.getBody().path("orderNo").asText();
        assertThat(orderNo).startsWith("SP-").hasSize(32);

        var detail = client.exchange(CustomerOrderController.PATH, HttpMethod.GET,
                new HttpEntity<>(headers(customerToken("7001"))), JsonNode.class, orderNo);
        assertThat(detail.getStatusCode()).isEqualTo(HttpStatus.OK);
        var items = detail.getBody().path("items");
        assertThat(items.size()).isEqualTo(3);
        assertThat(items.get(0).path("productName").asText()).isEqualTo("ServicePilot 模拟鼠标");
        assertThat(items.get(0).path("model").asText()).isEqualTo("DEMO-MOUSE");
        assertThat(items.get(0).path("quantity").asInt()).isEqualTo(3);
        assertThat(items.get(1).path("productName").asText()).isEqualTo("ServicePilot 模拟笔记本");
        assertThat(items.get(2).path("productId").asText()).isEqualTo("81");
        for (var item : items) {
            assertThat(item.path("status").asText()).isEqualTo("PENDING_SIGNATURE");
            assertThat(item.path("deliveredAt").isNull()).isTrue();
            assertThat(item.path("devices").size()).isZero();
        }

        var replay = post(token, key, request);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(created.getBody());
        assertError(post(token, key, order(line("82", 1))), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertThat(savedOrders()).isEqualTo(1);
    }

    @Test
    void requiresActiveSupportAndAcceptsOnlyOrderItemInputs() {
        var request = order(line("81", 1));
        assertError(post(null, key, request), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(post(customerToken("7001"), key, request), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(post(supportToken("7203", "7001"), key, request), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(post(supportToken("7204", "7001"), key, request), HttpStatus.FORBIDDEN, "FORBIDDEN");

        String token = supportToken("7201", "7001");
        assertError(post(token, null, request), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(post(token, key, Map.of("customerId", "7002", "items", List.of(line("81", 1)))),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(post(token, key, Map.of("items", List.of())), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(post(token, key, order(line("81", 0))), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(post(token, key, order(line("81", 65_536))), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(post(token, key, Map.of("items", List.of(Map.of("productId", 81, "quantity", 1)))),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(savedOrders()).isZero();
    }

    @Test
    void rejectsMissingOrInactiveReferencesWithoutRecordingAnOrder() {
        var request = order(line("81", 1));
        assertError(post(supportToken("7201", "9999"), key, request), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(post(supportToken("7201", "7003"), key, request), HttpStatus.UNPROCESSABLE_ENTITY, "CUSTOMER_INACTIVE");
        String token = supportToken("7201", "7001");
        for (String productId : List.of("83", "9999")) {
            assertError(post(token, key, order(line("81", 1), line(productId, 1))),
                    HttpStatus.UNPROCESSABLE_ENTITY, "ORDER_PRODUCT_UNAVAILABLE");
        }
        assertThat(savedOrders()).isZero();
    }

    @Test
    void rollsBackOrderHeaderAndFirstItemWhenTheSecondItemFails() {
        int headersBefore = jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE customer_id = 7001", Integer.class);
        int itemsBefore = jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_item AS item
                JOIN orders AS o ON item.order_id = o.id WHERE o.customer_id = 7001
                """, Integer.class);
        var result = post(supportToken("7201", "7001"), key, order(line("81", 1), line("82", 43_210)));
        assertError(result, HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE customer_id = 7001", Integer.class))
                .isEqualTo(headersBefore);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_item AS item
                JOIN orders AS o ON item.order_id = o.id WHERE o.customer_id = 7001
                """, Integer.class)).isEqualTo(itemsBefore);
        assertThat(savedOrders()).isZero();
    }

    @Test
    void concurrentRetriesReturnTheSameOrder() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        String token = supportToken("7201", "7001");
        var request = order(line("81", 2));
        try {
            var first = pool.submit(() -> {
                start.await();
                return post(token, key, request);
            });
            var second = pool.submit(() -> {
                start.await();
                return post(token, key, request);
            });
            start.countDown();
            var one = first.get(12, TimeUnit.SECONDS);
            var two = second.get(12, TimeUnit.SECONDS);
            assertThat(one.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(two.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(one.getBody()).isEqualTo(two.getBody());
            assertThat(one.getHeaders().containsKey("Idempotency-Replayed"))
                    .isNotEqualTo(two.getHeaders().containsKey("Idempotency-Replayed"));
            assertThat(savedOrders()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private int savedOrders() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM idempotency_record WHERE operation = ? AND idempotency_key = ?
                """, Integer.class, OrderWriteService.OPERATION, key);
    }

    private ResponseEntity<JsonNode> post(String token, String idempotencyKey, Object body) {
        var headers = headers(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(SupportOrderController.PATH, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private static HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.set("traceparent", "00-" + TRACE_ID + "-00f067aa0ba902b7-01");
        headers.set("X-Customer-Id", "7002");
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    private static String supportToken(String actorId, String customerId) {
        return SUPPORT_TOKENS.issue(SupportCredentials.AUDIENCE, actorId, Map.of("customer_id", customerId));
    }

    private static String customerToken(String customerId) {
        return CUSTOMER_TOKENS.issue("servicepilot-customer", customerId, Map.of());
    }

    private static Map<String, Object> order(Object... lines) {
        return Map.of("items", List.of(lines));
    }

    private static Map<String, Object> line(String productId, int quantity) {
        return Map.of("productId", productId, "quantity", quantity);
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }

    @Test
    void rejectsUnsignedProductOverflow() {
        assertError(post(supportToken("7201","7001"), key, order(line("18446744073709551616", 1))),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
