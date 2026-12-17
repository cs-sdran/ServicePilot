package com.servicepilot.order;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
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
@ActiveProfiles({"mysql", "order-write-http", "order-http", "repair-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class SupportDeviceRegistrationHttpTest {

    private static final String SUPPORT_ISSUER = "https://servicepilot.test/support-issuer";
    private static final String CUSTOMER_ISSUER = "https://servicepilot.test/customer-issuer";
    private static final TestJwtIssuer SUPPORT_TOKENS = new TestJwtIssuer(SUPPORT_ISSUER);
    private static final TestJwtIssuer CUSTOMER_TOKENS = new TestJwtIssuer(CUSTOMER_ISSUER);
    private static final String REPAIR_PATH = "/api/v1/repair-tickets";

    private final String key = "device-registration-it-" + UUID.randomUUID();
    private final String serial = "SIM-" + UUID.randomUUID();
    private final List<String> createdOrders = new ArrayList<>();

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
        for (String orderNo : createdOrders) {
            jdbc.update("""
                    DELETE a FROM ticket_action a JOIN after_sales_ticket t ON t.id = a.ticket_id
                    JOIN order_item i ON i.id = t.order_item_id JOIN orders o ON o.id = i.order_id
                    WHERE o.order_no = ?
                    """, orderNo);
            jdbc.update("""
                    DELETE t FROM after_sales_ticket t JOIN order_item i ON i.id = t.order_item_id
                    JOIN orders o ON o.id = i.order_id WHERE o.order_no = ?
                    """, orderNo);
            jdbc.update("""
                    DELETE d FROM device_instance d JOIN order_item i ON i.id = d.order_item_id
                    JOIN orders o ON o.id = i.order_id WHERE o.order_no = ?
                    """, orderNo);
            jdbc.update("DELETE FROM order_item WHERE order_id = (SELECT id FROM orders WHERE order_no = ?)", orderNo);
            jdbc.update("DELETE FROM orders WHERE order_no = ?", orderNo);
        }
        jdbc.update("DELETE FROM idempotency_record WHERE idempotency_key LIKE CONCAT(?, '%')", key);
    }

    @Test
    void registersBothUnitsOfANewOrderAndRepairsOnlyTheSelectedUnitAfterReceipt() {
        var line = createOrder(2);
        String token = support("7201", "7001");
        assertThat(item(line).path("devices").size()).isZero();
        var first = register(line, token, key + "-A", "  " + serial + "-a  ");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getBody().path("orderNo").asText()).isEqualTo(line.orderNo());
        assertThat(first.getBody().path("orderItemId").asText()).isEqualTo(line.itemId());
        assertThat(first.getBody().path("serialNumber").asText()).matches("SIM-[A-F0-9-]+");
        var repair = Map.of("orderNo", line.orderNo(), "orderItemId", line.itemId(),
                "deviceInstanceId", first.getBody().path("deviceInstanceId").asText(), "faultSummary", "Screen flickers");
        assertError(post(REPAIR_PATH, token, key + "-repair", repair),
                HttpStatus.UNPROCESSABLE_ENTITY, "ORDER_ITEM_NOT_SERVICEABLE");
        assertThat(post(SupportOrderController.RECEIPT_PATH, token, key + "-receipt",
                Map.of("deliveredAt", Instant.now().truncatedTo(ChronoUnit.MICROS).toString()),
                line.orderNo(), line.itemId()).getStatusCode()).isEqualTo(HttpStatus.OK);

        var second = register(line, token, key + "-B", serial + "-B");
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String secondId = second.getBody().path("deviceInstanceId").asText();
        assertThat(item(line).path("devices").get(1).path("deviceInstanceId").asText()).isEqualTo(secondId);
        var secondRepair = Map.of("orderNo", line.orderNo(), "orderItemId", line.itemId(),
                "deviceInstanceId", secondId, "faultSummary", "Screen flickers");
        var ticket = post(REPAIR_PATH, token, key + "-repair-second", secondRepair);
        assertThat(ticket.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(ticket.getBody().path("deviceInstanceId").asText()).isEqualTo(secondId);
        assertThat(ticket.getBody().path("ticketNo").asText()).isNotBlank();
    }

    @Test
    void replaysNormalizedSerialAfterCapacityIsFullAndRejectsChangedRequests() {
        var line = createOrder(1);
        String token = support("7201", "7001");
        var first = register(line, token, key, serial + "-a");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var replay = register(line, token, key, " " + first.getBody().path("serialNumber").asText() + " ");
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertError(register(line, token, key, serial + "-b"), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertError(register(line, token, key + "-new", serial + "-b"), HttpStatus.CONFLICT, "ORDER_ITEM_DEVICE_LIMIT");
        assertThat(item(line).path("devices").size()).isEqualTo(1);
    }

    @Test
    void validatesCallerOwnershipCancelledStateAndRequest() {
        var line = createOrder(2);
        String token = support("7201", "7001");
        assertError(register(line, customer(), key, serial), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(register(line, support("7204", "7001"), key, serial), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(register(line, support("7201", "7002"), key, serial), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(register(new OrderLine(line.orderNo(), "4201"), token, key, serial),
                HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(register(new OrderLine("SP2025121101", "4204"), token, key, serial),
                HttpStatus.CONFLICT, "DEVICE_REGISTRATION_STATE_CONFLICT");
        assertError(register(line, token, null, serial), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(register(line, token, key, " "), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(register(line, token, key, "A".repeat(65)), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(register(line, token, key, "ABC\n123"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(item(line).path("devices").size()).isZero();
    }

    @Test
    void onlyOneOfTwoConcurrentRegistrationsCanUseTheLastSlot() throws Exception {
        var line = createOrder(1);
        assertOneRejected(
                () -> register(line, support("7201", "7001"), key + "-A", serial + "-a"),
                () -> register(line, support("7205", "7001"), key + "-B", serial + "-b"),
                "ORDER_ITEM_DEVICE_LIMIT");
        assertThat(item(line).path("devices").size()).isEqualTo(1);
    }

    @Test
    void theDatabaseRejectsTheSameSerialOnTwoOrdersEvenUnderConcurrency() throws Exception {
        var first = createOrder(1);
        var second = createOrder(1);
        assertOneRejected(
                () -> register(first, support("7201", "7001"), key + "-A", serial + "-a"),
                () -> register(second, support("7205", "7001"), key + "-B", serial + "-A"),
                "DEVICE_SERIAL_ALREADY_REGISTERED");
        assertThat(item(first).path("devices").size() + item(second).path("devices").size()).isEqualTo(1);
    }

    private OrderLine createOrder(int quantity) {
        var body = Map.of("items", List.of(Map.of("productId", "81", "quantity", quantity)));
        var created = post(SupportOrderController.PATH, support("7201", "7001"), key + "-order-" + createdOrders.size(), body);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orderNo = created.getBody().path("orderNo").asText();
        createdOrders.add(orderNo);
        return new OrderLine(orderNo, orderDetail(orderNo).path("items").get(0).path("orderItemId").asText());
    }

    private JsonNode item(OrderLine line) {
        return orderDetail(line.orderNo()).path("items").get(0);
    }

    private JsonNode orderDetail(String orderNo) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(customer());
        var response = client.exchange(CustomerOrderController.PATH, HttpMethod.GET, new HttpEntity<>(headers),
                JsonNode.class, orderNo);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> register(OrderLine line, String token, String idempotencyKey, String value) {
        return post(SupportOrderController.DEVICE_PATH, token, idempotencyKey, Map.of("serialNumber", value),
                line.orderNo(), line.itemId());
    }

    private ResponseEntity<JsonNode> post(String path, String token, String idempotencyKey, Object body, String... args) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return client.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class, (Object[]) args);
    }

    private static void assertOneRejected(Callable<ResponseEntity<JsonNode>> first, Callable<ResponseEntity<JsonNode>> second,
                                          String code) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var a = pool.submit(() -> {
                start.await();
                return first.call();
            });
            var b = pool.submit(() -> {
                start.await();
                return second.call();
            });
            start.countDown();
            var responses = List.of(a.get(12, TimeUnit.SECONDS), b.get(12, TimeUnit.SECONDS));
            assertThat(responses).extracting(ResponseEntity::getStatusCode)
                    .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
            var rejected = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.CONFLICT).findFirst().orElseThrow();
            assertError(rejected, HttpStatus.CONFLICT, code);
        } finally {
            pool.shutdownNow();
        }
    }

    private static String support(String actorId, String customerId) {
        return SUPPORT_TOKENS.issue(SupportCredentials.AUDIENCE, actorId, Map.of("customer_id", customerId));
    }

    private static String customer() {
        return CUSTOMER_TOKENS.issue("servicepilot-customer", "7001", Map.of());
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }

    private record OrderLine(String orderNo, String itemId) {}

    @Test
    void rejectsEmbeddedTabInSerial() {
        assertError(register(createOrder(1), support("7201","7001"), key, "SN\t42"),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
