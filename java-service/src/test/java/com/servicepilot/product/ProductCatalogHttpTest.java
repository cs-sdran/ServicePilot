package com.servicepilot.product;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.support.SupportCredentials;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles({"mysql", "catalog-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class ProductCatalogHttpTest {

    private static final String ISSUER = "https://servicepilot.test/catalog-support";
    private static final TestJwtIssuer TOKENS = new TestJwtIssuer(ISSUER);

    @Autowired
    private TestRestTemplate client;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String publicKey = TOKENS.publicKeyLocation();
        registry.add("servicepilot.security.support-public-key", () -> publicKey);
        registry.add("servicepilot.security.support-issuer", () -> ISSUER);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_WRITE_IT_URL"));
    }

    @Test
    void returnsProductIdAndCurrentDetailsForTheRequestedSku() {
        var response = lookup(support("7201"), " DEMO-14 ");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("productId").textValue()).isEqualTo("81");
        assertThat(response.getBody().path("sku").textValue()).isEqualTo("DEMO-14");
        assertThat(response.getBody().path("name").textValue()).isEqualTo("ServicePilot 模拟笔记本");
        assertThat(response.getBody().path("model").textValue()).isEqualTo("DEMO-14");
    }

    @Test
    void usesTheSameErrorForRetiredAndUnknownProducts() {
        String token = support("7201");
        var retired = lookup(token, "DEMO-RETIRED");
        var missing = lookup(token, "MISSING-SKU");
        assertError(retired, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(missing, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertThat(retired.getBody().path("message")).isEqualTo(missing.getBody().path("message"));
        assertThat(retired.getBody().has("productId")).isFalse();
    }

    @Test
    void requiresAValidSupportCredentialAndAnActiveSupportAccount() {
        assertError(lookup(null, "DEMO-14"), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        String customer = TOKENS.issue("servicepilot-customer", "7001", Map.of());
        assertError(lookup(customer, "DEMO-14"), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(lookup(support("7203"), "DEMO-14"), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(lookup(support("7204"), "DEMO-14"), HttpStatus.FORBIDDEN, "FORBIDDEN");
    }

    @Test
    void rejectsMissingBlankAndTooLongSkus() {
        String token = support("7201");
        assertError(lookup(token, null), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(lookup(token, "  "), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(lookup(token, "A".repeat(65)), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

    @Test
    void pagesByProductIdAndSkipsTheRetiredProductBetweenPages() {
        String token = support("7201");
        var first = list(token, "?limit=1&cursor=85");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("items").size()).isEqualTo(1);
        assertThat(first.getBody().path("items").get(0).path("productId").textValue()).isEqualTo("84");
        assertThat(first.getBody().path("nextCursor").textValue()).isEqualTo("84");

        var second = list(token, "?limit=1&cursor=" + first.getBody().path("nextCursor").textValue());
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().path("items").get(0).path("productId").textValue()).isEqualTo("82");
        assertThat(second.getBody().path("nextCursor").textValue()).isEqualTo("82");

        var last = list(token, "?cursor=" + second.getBody().path("nextCursor").textValue());
        assertThat(last.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(last.getBody().path("items").size()).isEqualTo(1);
        assertThat(last.getBody().path("items").get(0).path("sku").textValue()).isEqualTo("DEMO-14");
        assertThat(last.getBody().path("nextCursor").isNull()).isTrue();
    }

    @Test
    void continuesFromThePreviousBoundaryAfterANewProductIsInserted() {
        String token = support("7201");
        var first = list(token, "?limit=1");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        String cursor = first.getBody().path("nextCursor").textValue();
        assertThat(cursor).isNotBlank();
        String sku = "IT-CATALOG-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO product (sku, name, model, status, created_at, updated_at)
                VALUES (?, 'Catalog fixture', 'IT', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, sku);
        try {
            var refreshed = list(token, "?limit=1");
            assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(refreshed.getBody().path("items").get(0).path("sku").textValue()).isEqualTo(sku);

            var second = list(token, "?limit=1&cursor=" + cursor);
            assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
            var continuation = second.getBody().path("items").get(0);
            assertThat(continuation.path("sku").textValue()).isNotEqualTo(sku);
            assertThat(continuation.path("productId").textValue()).isNotEqualTo(cursor);
        } finally {
            jdbc.update("DELETE FROM product WHERE sku = ?", sku);
        }
    }

    @Test
    void validatesListParametersAndRequiresAnActiveSupportAccount() {
        String token = support("7201");
        assertError(list(null, ""), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(list(support("7204"), ""), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(list(token, "?limit=0"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(list(token, "?limit=101"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(list(token, "?cursor=18446744073709551616"), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");

        var empty = list(token, "?cursor=1");
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(empty.getBody().path("items").size()).isZero();
        assertThat(empty.getBody().path("nextCursor").isNull()).isTrue();
    }

    private ResponseEntity<JsonNode> list(String token, String query) {
        return client.exchange(ProductCatalogController.AVAILABLE_PATH + query, HttpMethod.GET,
                request(token), JsonNode.class);
    }

    private ResponseEntity<JsonNode> lookup(String token, String sku) {
        var request = request(token);
        if (sku == null) {
            return client.exchange(ProductCatalogController.PATH, HttpMethod.GET, request, JsonNode.class);
        }
        return client.exchange(ProductCatalogController.PATH + "?sku={sku}", HttpMethod.GET, request, JsonNode.class, sku);
    }

    private static HttpEntity<Void> request(String token) {
        var headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return new HttpEntity<>(headers);
    }

    private static String support(String userId) {
        return TOKENS.issue(SupportCredentials.AUDIENCE, userId, Map.of("customer_id", "7001"));
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().path("code").textValue()).isEqualTo(code);
    }

    @Test
    void rejectsSignedCursor() {
        assertError(list(support("7201"), "?cursor=-1"),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
