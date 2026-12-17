package com.servicepilot.customer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.support.SupportCredentials;
import com.servicepilot.testing.TestJwtIssuer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles({"mysql", "customer-profile-http", "order-write-http", "order-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class CustomerProfileHttpTest {

    private static final String ISSUER = "https://servicepilot.test/customer-profile-support";
    private static final TestJwtIssuer TOKENS = new TestJwtIssuer(ISSUER);

    private final String key = "customer-profile-" + UUID.randomUUID();
    private final List<String> customerNumbers = new ArrayList<>();

    @Autowired
    private TestRestTemplate client;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String publicKey = TOKENS.publicKeyLocation();
        registry.add("servicepilot.security.support-public-key", () -> publicKey);
        registry.add("servicepilot.security.support-issuer", () -> ISSUER);
        registry.add("servicepilot.security.customer-public-key", () -> publicKey);
        registry.add("servicepilot.security.customer-issuer", () -> ISSUER);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_WRITE_IT_URL"));
    }

    @BeforeEach
    void useAnHttpClientWithPatchSupport() {
        client.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    @AfterEach
    void removeTestData() {
        if (customerNumbers.isEmpty()) {
            return;
        }
        jdbc.update("DELETE FROM idempotency_record WHERE idempotency_key LIKE CONCAT(?, '%')", key);
        for (String customerNo : customerNumbers) {
            jdbc.update("""
                    DELETE i FROM order_item i JOIN orders o ON o.id = i.order_id
                    JOIN customer c ON c.id = o.customer_id WHERE c.customer_no = ?
                    """, customerNo);
            jdbc.update("DELETE o FROM orders o JOIN customer c ON c.id = o.customer_id WHERE c.customer_no = ?",
                    customerNo);
            jdbc.update("DELETE FROM customer WHERE customer_no = ?", customerNo);
        }
    }

    @Test
    void selectsTheCustomerFromTheVerifiedScopeOfTheSameOperator() {
        var first = current(support("7201", "7001"));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("customerId").textValue()).isEqualTo("7001");
        assertThat(first.getBody().path("customerNo").textValue()).isEqualTo("DEMO-C001");
        assertThat(first.getBody().path("displayName").textValue()).isEqualTo("模拟客户一");
        assertThat(first.getBody().path("status").textValue()).isEqualTo("ACTIVE");
        assertThat(first.getBody().size()).isEqualTo(4);

        var second = current(support("7201", "7002"));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().path("customerId").textValue()).isEqualTo("7002");
        assertThat(second.getBody().path("customerNo").textValue()).isEqualTo("DEMO-C002");
    }

    @Test
    void rejectsARequestParameterThatAttemptsToSelectAnotherCustomer() {
        String token = support("7201", "7001");
        var response = request(CustomerProfileController.PATH + "?customerId=7002", token);
        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(response.getBody().has("customerId")).isFalse();
        assertThat(current(token).getBody().path("customerId").textValue()).isEqualTo("7001");
    }

    @Test
    void requiresAValidSupportCredentialAndAnEnabledSupportAccount() {
        assertError(current(null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(current(TOKENS.issue("servicepilot-customer", "7001", Map.of())),
                HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(current(TOKENS.issue(SupportCredentials.AUDIENCE, "7201", Map.of())),
                HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(current(support("7203", "7001")), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(current(support("7204", "7001")), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @Test
    void displaysAnAuthorizedInactiveCustomerAndReturnsNotFoundForAMissingCustomer() {
        var inactive = current(support("7201", "7003"));
        assertThat(inactive.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inactive.getBody().path("customerId").textValue()).isEqualTo("7003");
        assertThat(inactive.getBody().path("status").textValue()).isEqualTo("INACTIVE");
        assertError(current(support("7201", "7999")), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
    }

    @Test
    void renamesOnlyTheDisplayNameOfTheAuthorizedCustomer() {
        String customer = addCustomer("INACTIVE");
        String token = support("7201", customer);
        var before = current(token).getBody();

        var result = rename(token, key, Map.of("displayName", "  模拟客户新名称  "));
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody().path("displayName").textValue()).isEqualTo("模拟客户新名称");
        for (String field : List.of("customerId", "customerNo", "status")) {
            assertThat(result.getBody().path(field)).isEqualTo(before.path(field));
        }
        assertThat(current(token).getBody()).isEqualTo(result.getBody());
    }

    @Test
    void replaysTheOriginalRenameWithoutReplacingALaterName() {
        String token = support("7201", addCustomer("ACTIVE"));
        var first = rename(token, key, Map.of("displayName", "  第一名称  "));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rename(token, key + "-next", Map.of("displayName", "第二名称")).getStatusCode()).isEqualTo(HttpStatus.OK);

        var replay = rename(token, key, Map.of("displayName", "第一名称"));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(current(token).getBody().path("displayName").textValue()).isEqualTo("第二名称");
        assertError(rename(token, key, Map.of("displayName", "第三名称")), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void bindsTheKeyToTheAuthorizedCustomerAndRejectsAlternateTargetParameters() {
        String token = support("7201", addCustomer("ACTIVE"));
        String other = addCustomer("ACTIVE");
        String otherToken = support("7201", other);
        var name = Map.of("displayName", "新名称");
        assertThat(rename(token, key, name).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertError(rename(otherToken, key, name), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertError(rename(token, key + "-other", Map.of("displayName", "尝试更名", "customerId", other)),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(write(CustomerProfileController.PATH + "?customerId=" + other, token, key + "-query", name),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(current(otherToken).getBody().path("displayName").textValue()).isEqualTo("原始模拟名称");
    }

    @Test
    void rejectsUnsupportedFieldsInvalidNamesAndUnauthorizedRenames() {
        String customer = addCustomer("ACTIVE");
        String token = support("7201", customer);
        var body = Map.of("displayName", "尝试更名");
        assertError(rename(null, key, body), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(rename(support("7204", customer), key, body), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(rename(support("7201", "7999"), key, body), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(rename(token, null, body), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(rename(token, key, Map.of("displayName", "  ")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(rename(token, key, Map.of("displayName", "A".repeat(101))), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(rename(token, key, Map.of("displayName", "Name\n")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(rename(token, key, Map.of("displayName", "新名", "status", "INACTIVE")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(current(token).getBody().path("displayName").textValue()).isEqualTo("原始模拟名称");
    }

    @Test
    void changingCustomerStatusControlsNewOrdersWhileExistingOrdersAreReadable() {
        String customerId = addCustomer("ACTIVE");
        String token = support("7201", customerId);
        var created = createOrder(token, key + "-before");
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orderNo = created.getBody().path("orderNo").textValue();

        var deactivated = changeStatus(token, key + "-disable", "INACTIVE");
        assertThat(deactivated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(deactivated.getBody().path("customerId").textValue()).isEqualTo(customerId);
        assertThat(deactivated.getBody().path("displayName").textValue()).isEqualTo("原始模拟名称");
        assertThat(deactivated.getBody().path("status").textValue()).isEqualTo("INACTIVE");
        assertError(createOrder(token, key + "-blocked"), HttpStatus.UNPROCESSABLE_ENTITY, "CUSTOMER_INACTIVE");
        String customerToken = TOKENS.issue("servicepilot-customer", customerId, Map.of());
        var oldOrder = request("/api/v1/orders/" + orderNo, customerToken);
        assertThat(oldOrder.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(oldOrder.getBody().path("orderNo").textValue()).isEqualTo(orderNo);
        assertThat(oldOrder.getBody().path("status").textValue()).isEqualTo("PLACED");

        assertThat(changeStatus(token, key + "-enable", "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(current(token).getBody().path("status").textValue()).isEqualTo("ACTIVE");
        assertThat(createOrder(token, key + "-resumed").getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void replaysTheOldStatusResponseWithoutUndoingReactivation() {
        String token = support("7201", addCustomer("ACTIVE"));
        var first = changeStatus(token, key, "INACTIVE");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertError(changeStatus(token, key, "ACTIVE"), HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertThat(changeStatus(token, key + "-enable", "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);

        var replay = changeStatus(token, key, "INACTIVE");
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(current(token).getBody().path("status").textValue()).isEqualTo("ACTIVE");
    }

    @Test
    void rejectsAnUnauthorizedStatusChangeOrInvalidTarget() {
        String customerId = addCustomer("ACTIVE");
        String token = support("7201", customerId);
        assertError(changeStatus(null, key, "INACTIVE"), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(changeStatus(support("7204", customerId), key, "INACTIVE"), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(changeStatus(support("7201", "7999"), key, "INACTIVE"), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(changeStatus(token, null, "INACTIVE"), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(changeStatus(token, key, "SUSPENDED"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(write(CustomerProfileController.STATUS_PATH, token, key, Map.of("status", "INACTIVE", "customerId", "7001")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(write(CustomerProfileController.STATUS_PATH + "?customerId=7001", token, key, Map.of("status", "INACTIVE")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(current(token).getBody().path("status").textValue()).isEqualTo("ACTIVE");
    }

    private String addCustomer(String status) {
        String number = "IT-NAME-" + UUID.randomUUID().toString().substring(0, 20);
        jdbc.update("""
                INSERT INTO customer (customer_no, display_name, status, created_at, updated_at)
                VALUES (?, '原始模拟名称', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, number, status);
        customerNumbers.add(number);
        return jdbc.queryForObject("SELECT CAST(id AS CHAR) FROM customer WHERE customer_no = ?", String.class, number);
    }

    private ResponseEntity<JsonNode> rename(String token, String key, Map<String, String> body) {
        return write(CustomerProfileController.PATH, token, key, body);
    }

    private ResponseEntity<JsonNode> changeStatus(String token, String key, String status) {
        return write(CustomerProfileController.STATUS_PATH, token, key, Map.of("status", status));
    }

    private ResponseEntity<JsonNode> createOrder(String token, String key) {
        var headers = writeHeaders(token, key);
        var body = Map.of("items", List.of(Map.of("productId", "81", "quantity", 1)));
        return client.exchange("/api/v1/support/orders", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> write(String path, String token, String key, Map<String, String> body) {
        return client.exchange(path, HttpMethod.PATCH, new HttpEntity<>(body, writeHeaders(token, key)), JsonNode.class);
    }

    private static HttpHeaders writeHeaders(String token, String key) {
        var headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private ResponseEntity<JsonNode> current(String token) {
        return request(CustomerProfileController.PATH, token);
    }

    private ResponseEntity<JsonNode> request(String path, String token) {
        var headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return client.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private static String support(String employee, String customer) {
        return TOKENS.issue(SupportCredentials.AUDIENCE, employee, Map.of("customer_id", customer));
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().path("code").textValue()).isEqualTo(code);
    }

    @Test
    void rejectsInvisibleLineBreakInName() {
        assertError(rename(support("7201","7001"), key, Map.of("displayName", "李\n先生")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
