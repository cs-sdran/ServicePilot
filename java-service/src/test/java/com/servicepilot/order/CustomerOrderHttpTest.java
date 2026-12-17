package com.servicepilot.order;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.testing.TestJwtIssuer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles({"mysql", "order-http", "warranty-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_IT_URL", matches = "jdbc:mysql:.*")
class CustomerOrderHttpTest {

    private static final String ISSUER = "https://servicepilot.test/customer-issuer";
    private static final TestJwtIssuer TRUSTED_ISSUER = new TestJwtIssuer(ISSUER);
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";

    @Autowired
    private TestRestTemplate client;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String keyLocation = TRUSTED_ISSUER.publicKeyLocation();
        registry.add("servicepilot.security.customer-public-key", () -> keyLocation);
        registry.add("servicepilot.security.customer-issuer", () -> ISSUER);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_IT_URL"));
    }

    @Test
    void groupsTwoDevicesUnderOneItemAndKeepsTheItemWithoutDevices() {
        var response = get("SP2025120901", customerToken("7001"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        var body = response.getBody();
        assertThat(body.path("orderNo").asText()).isEqualTo("SP2025120901");
        assertThat(body.path("status").asText()).isEqualTo("SIGNED");
        var items = body.path("items");
        assertThat(items.size()).isEqualTo(2);

        var laptop = items.get(0);
        assertThat(laptop.path("orderItemId").isTextual()).isTrue();
        assertThat(laptop.path("orderItemId").asText()).isEqualTo("4201");
        assertThat(laptop.path("productId").isTextual()).isTrue();
        assertThat(laptop.path("productId").asText()).isEqualTo("81");
        assertThat(laptop.path("productName").asText()).isEqualTo("ServicePilot 模拟笔记本");
        assertThat(laptop.path("model").asText()).isEqualTo("DEMO-14");
        assertThat(laptop.path("quantity").asInt()).isEqualTo(2);
        assertThat(laptop.path("status").asText()).isEqualTo("SIGNED");
        var devices = laptop.path("devices");
        assertThat(devices.size()).isEqualTo(2);
        assertThat(devices.get(0).path("deviceInstanceId").isTextual()).isTrue();
        assertThat(devices.get(0).path("deviceInstanceId").asText()).isEqualTo("6101");
        assertThat(devices.get(1).path("deviceInstanceId").asText()).isEqualTo("6102");
        assertThat(devices.get(1).path("serialNumber").asText()).isEqualTo("SP-DEMO-014-B");

        var mouse = items.get(1);
        assertThat(mouse.path("orderItemId").asText()).isEqualTo("4202");
        assertThat(mouse.path("devices").isArray()).isTrue();
        assertThat(mouse.path("devices").size()).isZero();
    }

    @Test
    void returnsTheOrderedProductSnapshotAndConvertsUtcDeliveryToShanghai() {
        var response = get("SP2025121001", customerToken("7001"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var item = response.getBody().path("items").get(0);
        assertThat(item.path("productName").asText()).isEqualTo("ServicePilot 旧款模拟笔记本");
        assertThat(item.path("deliveredAt").asText()).isEqualTo("2025-12-10T00:30:00+08:00");
        assertThat(item.path("signedOn").asText()).isEqualTo("2025-12-10");
    }

    @Test
    void representsUnknownDeliveryWithNullFields() {
        var response = get("SP2025121101", customerToken("7001"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var item = response.getBody().path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(item.path("deliveredAt").isNull()).isTrue();
        assertThat(item.path("signedOn").isNull()).isTrue();
    }

    @Test
    void makesMissingAndOtherCustomersOrdersIndistinguishable() {
        String token = customerToken("7002");
        var hidden = get("SP2025120901", token);
        var missing = get("SP-NOT-FOUND", token);
        assertError(hidden, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(missing, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertThat(hidden.getBody()).isEqualTo(missing.getBody());
        assertThat(get("SP2025121102", token).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void requiresCustomerCredentialsAndValidOrderNumber() {
        assertError(get("SP2025120901", null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        String support = TRUSTED_ISSUER.issue("servicepilot-support", "7201", Map.of("customer_id", "7001"));
        assertError(get("SP2025120901", support), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(get("A".repeat(33), customerToken("7001")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

    @Test
    void keepsBothOrdersWithTheSameTimestampWhenPaging() {
        String token = customerToken("7001");
        var first = list(token, "?limit=1");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderNumbers(first.getBody())).containsExactly("SP2025121101");

        var second = list(token, "?limit=1&cursor=" + first.getBody().path("nextCursor").asText());
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderNumbers(second.getBody())).containsExactly("SP2025121001");
        assertThat(second.getBody().path("items").get(0).path("placedAt").asText())
                .isEqualTo("2025-12-08T03:00:00.123456Z");
        String secondCursor = second.getBody().path("nextCursor").asText();
        assertThat(secondCursor).isEqualTo("2025-12-08T03:00:00.123456Z~4102");

        var third = list(token, "?limit=1&cursor=" + secondCursor);
        assertThat(third.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderNumbers(third.getBody())).containsExactly("SP2025120901");
        assertThat(third.getBody().path("nextCursor").isNull()).isTrue();
    }

    @Test
    void limitsTheOrderListToTheCustomerFromTheToken() {
        assertError(list(null, ""), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        var response = list(customerToken("7002"), "?customerId=7001");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(orderNumbers(response.getBody())).containsExactly("SP2025121102");
        assertThat(response.getBody().path("nextCursor").isNull()).isTrue();

        var empty = list(customerToken("7002"), "?cursor=2025-12-08T03:00:00.123456Z~4102");
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderNumbers(empty.getBody())).isEmpty();
        assertThat(empty.getBody().path("nextCursor").isNull()).isTrue();
    }

    @Test
    void validatesOrderListBoundsAndCursor() {
        String token = customerToken("7001");
        assertThat(list(token, "?limit=100").getStatusCode()).isEqualTo(HttpStatus.OK);
        for (String query : List.of("?limit=0", "?limit=101", "?limit=abc", "?cursor=4102",
                "?cursor=2025-02-30T03:00:00Z~4102", "?cursor=2025-12-08T03:00:00Z~18446744073709551616")) {
            assertError(list(token, query), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        }
    }

    @Test
    void usesAnOrderFromTheListToQueryDetailsAndWarranty() {
        String token = customerToken("7001");
        var list = list(token, "");
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        var orderNo = orderNumbers(list.getBody()).stream().filter("SP2025120901"::equals).findFirst().orElseThrow();
        var order = get(orderNo, token);
        assertThat(order.getStatusCode()).isEqualTo(HttpStatus.OK);
        String itemId = order.getBody().path("items").get(0).path("orderItemId").asText();
        var warranty = client.exchange("/api/v1/orders/{orderNo}/items/{itemId}/warranty", HttpMethod.GET,
                new HttpEntity<>(headers(token)), JsonNode.class, orderNo, itemId);
        assertThat(warranty.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(warranty.getBody().path("orderItemId").asText()).isEqualTo(itemId);
        assertThat(warranty.getBody().path("signedOn").asText()).isEqualTo("2025-12-09");
    }

    private ResponseEntity<JsonNode> get(String orderNo, String token) {
        return client.exchange(CustomerOrderController.PATH, HttpMethod.GET, new HttpEntity<>(headers(token)),
                JsonNode.class, orderNo);
    }

    private ResponseEntity<JsonNode> list(String token, String query) {
        return client.exchange(CustomerOrderController.LIST_PATH + query, HttpMethod.GET,
                new HttpEntity<>(headers(token)), JsonNode.class);
    }

    private static List<String> orderNumbers(JsonNode page) {
        return StreamSupport.stream(page.path("items").spliterator(), false)
                .map(item -> item.path("orderNo").asText()).toList();
    }

    private static HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.set("traceparent", "00-" + TRACE_ID + "-00f067aa0ba902b7-01");
        headers.set("X-Customer-Id", "7001");
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    private static String customerToken(String customerId) {
        return TRUSTED_ISSUER.issue("servicepilot-customer", customerId, Map.of());
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
        assertThat(response.getBody().path("traceId").asText()).isEqualTo(TRACE_ID);
    }

    @Test
    void rejectsNegativeCursorTieBreaker() {
        assertError(list(customerToken("7001"), "?cursor=2025-12-08T03:00:00.123456Z~-1"),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
