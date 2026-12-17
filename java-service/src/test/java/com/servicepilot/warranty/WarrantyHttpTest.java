package com.servicepilot.warranty;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicepilot.BusinessTime;
import com.servicepilot.testing.TestJwtIssuer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
@ActiveProfiles({"mysql", "warranty-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_WARRANTY_IT_URL", matches = "jdbc:mysql:.*")
@Import(WarrantyHttpTest.FixedBusinessClock.class)
class WarrantyHttpTest {

    private static final String ISSUER = "https://servicepilot.test/customer-issuer";
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";
    private static final String PATH_PREFIX = "/api/v1/orders/SP2025120901/items/";
    private static final TestJwtIssuer TRUSTED_ISSUER = new TestJwtIssuer(ISSUER);

    @Autowired
    private TestRestTemplate client;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String publicKeyLocation = TRUSTED_ISSUER.publicKeyLocation();
        registry.add("servicepilot.security.customer-public-key", () -> publicKeyLocation);
        registry.add("servicepilot.security.customer-issuer", () -> ISSUER);
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_WARRANTY_IT_URL"));
    }

    @Test
    void returnsWarrantyUsingAuthenticatedCustomerAndShanghaiDate() {
        var response = get("4201", customerToken("7001"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        JsonNode body = response.getBody();
        assertThat(body.path("orderItemId").isTextual()).isTrue();
        assertThat(body.path("orderItemId").asText()).isEqualTo("4201");
        assertThat(body.path("status").asText()).isEqualTo("IN_WARRANTY");
        assertThat(body.path("signedOn").asText()).isEqualTo("2025-12-09");
        assertThat(body.path("expiresOn").asText()).isEqualTo("2026-12-09");
        assertThat(body.path("evaluatedOn").asText()).isEqualTo("2026-12-09");
        assertThat(body.path("rule").path("termMonths").asInt()).isEqualTo(12);
        assertThat(body.path("reasonCode").isNull()).isTrue();
    }

    @Test
    void returnsUndeterminedForMissingPolicyWithAnAccessibleItem() {
        var response = get("4202", customerToken("7001"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("status").asText()).isEqualTo("UNDETERMINED");
        assertThat(response.getBody().path("reasonCode").asText()).isEqualTo("WARRANTY_RULE_UNAVAILABLE");
        assertThat(response.getBody().path("rule").isNull()).isTrue();
    }

    @Test
    void makesMissingAndOtherCustomersItemsIndistinguishable() {
        String token = customerToken("7002");
        var otherCustomersItem = get("4201", token);
        var missingItem = get("9999", token);
        assertError(otherCustomersItem, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(missingItem, HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertThat(otherCustomersItem.getBody()).isEqualTo(missingItem.getBody());
    }

    @Test
    void rejectsOversizedUnsignedId() {
        var response = get("18446744073709551616", customerToken("7001"));
        assertError(response, HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(response.getBody().path("message").asText()).contains("正整数", "18446744073709551615");
    }

    @Test
    void requiresAnUnexpiredTokenForThisIssuerAndAudience() {
        String audience = WarrantySecurityConfiguration.CUSTOMER_AUDIENCE;
        Instant future = Instant.now().plusSeconds(600);
        assertError(get("4201", null), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        for (String token : List.of(
                new TestJwtIssuer(ISSUER).issue(audience, "7001", Map.of()),
                TRUSTED_ISSUER.issue("servicepilot-agent", "7001", Map.of()),
                TRUSTED_ISSUER.issueAs("https://servicepilot.test/other-issuer", audience, "7001", future, Map.of()),
                TRUSTED_ISSUER.issueAs(ISSUER, audience, "7001", Instant.now().minusSeconds(300), Map.of()),
                TRUSTED_ISSUER.issueAs(ISSUER, audience, "7001", null, Map.of()),
                TRUSTED_ISSUER.issue(audience, "invalid-customer", Map.of())
        )) {
            var response = get("4201", token);
            assertError(response, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
            assertThat(response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
        }
    }

    private ResponseEntity<JsonNode> get(String itemId, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("traceparent", TRACEPARENT);
        headers.set("X-Customer-Id", "7001");
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return client.exchange(PATH_PREFIX + itemId + "/warranty", HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE_ID);
        JsonNode body = response.getBody();
        assertThat(body.path("code").asText()).isEqualTo(code);
        assertThat(body.path("traceId").asText()).isEqualTo(TRACE_ID);
        assertThat(body.path("retryable").isBoolean()).isTrue();
        assertThat(body.path("details").isObject()).isTrue();
    }

    private static String customerToken(String subject) {
        return TRUSTED_ISSUER.issue(WarrantySecurityConfiguration.CUSTOMER_AUDIENCE, subject, Map.of());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedBusinessClock {
        @Bean
        @Primary
        Clock testBusinessClock() {
            return Clock.fixed(Instant.parse("2026-12-08T16:05:00Z"), BusinessTime.SHANGHAI);
        }
    }

    @Test
    void rejectsNegativeItemId() {
        assertError(get("-4201", customerToken("7001")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
