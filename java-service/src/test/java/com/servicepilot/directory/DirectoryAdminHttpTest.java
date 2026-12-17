package com.servicepilot.directory;

import java.io.IOException;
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
@ActiveProfiles({"mysql", "directory-admin-http", "customer-profile-http", "catalog-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class DirectoryAdminHttpTest {
    private static final String ISSUER = "https://servicepilot.test/directory-admin";
    private static final TestJwtIssuer TOKENS = new TestJwtIssuer(ISSUER);
    private final String key = "directory-it-" + UUID.randomUUID();
    private final String customerNo = "IT-DIR-" + UUID.randomUUID().toString().substring(0, 20);
    private final String username = "it-directory-" + UUID.randomUUID();

    @Autowired private TestRestTemplate client;
    @Autowired private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String publicKey = TOKENS.publicKeyLocation();
        registry.add("servicepilot.security.support-public-key", () -> publicKey);
        registry.add("servicepilot.security.support-issuer", () -> ISSUER);
        registry.add("servicepilot.security.directory-admin-ids", () -> "7201,7204");
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_WRITE_IT_URL"));
    }

    @BeforeEach
    void enablePatch() {
        client.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM idempotency_record WHERE idempotency_key LIKE CONCAT(?, '%')", key);
        jdbc.update("DELETE FROM sys_user WHERE username = ?", username);
        jdbc.update("DELETE FROM customer WHERE customer_no = ?", customerNo);
    }

    @Test
    void createsACustomerThatCanBeLookedUpAndUsedWithItsOwnAuthorizedScope() {
        var body = Map.of("customerNo", customerNo, "displayName", " 模拟建档 ");
        var first = call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, admin(), key, body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = first.getBody().path("customerId").textValue();
        assertThat(first.getBody().path("displayName").textValue()).isEqualTo("模拟建档");
        assertThat(first.getBody().path("status").textValue()).isEqualTo("ACTIVE");
        var replay = call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, admin(), key, body);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertError(call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, admin(), key + "-new", body),
                HttpStatus.CONFLICT, "CUSTOMER_NUMBER_ALREADY_EXISTS");
        var found = call(HttpMethod.GET, DirectoryAdminController.CUSTOMERS + "?customerNo=" + customerNo,
                admin(), null, null);
        assertThat(found.getBody()).isEqualTo(first.getBody());
        var current = call(HttpMethod.GET, "/api/v1/support/customers/current", support("7202", id), null, null);
        assertThat(current.getBody()).isEqualTo(first.getBody());
    }

    @Test
    void maintainsAnEmployeeAndDisablingItRevokesSupportOperations() {
        var body = Map.of("username", username, "roleCode", "SUPPORT");
        var created = call(HttpMethod.POST, DirectoryAdminController.USERS, admin(), key, body);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody().size()).isEqualTo(4);
        String id = created.getBody().path("userId").textValue();
        String employee = support(id, "7001");
        assertThat(call(HttpMethod.GET, "/api/v1/support/products?sku=DEMO-14", employee, null, null).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertError(call(HttpMethod.POST, DirectoryAdminController.USERS, admin(), key + "-new", body),
                HttpStatus.CONFLICT, "USERNAME_ALREADY_EXISTS");
        String status = DirectoryAdminController.USERS + "/" + id + "/status";
        var disabled = call(HttpMethod.PATCH, status, admin(), key + "-disable", Map.of("status", "INACTIVE"));
        assertThat(disabled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertError(call(HttpMethod.GET, "/api/v1/support/products?sku=DEMO-14", employee, null, null),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertThat(call(HttpMethod.PATCH, status, admin(), key + "-enable", Map.of("status", "ACTIVE")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        var replay = call(HttpMethod.PATCH, status, admin(), key + "-disable", Map.of("status", "INACTIVE"));
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        var found = call(HttpMethod.GET, DirectoryAdminController.USERS + "?username=" + username, admin(), null, null);
        assertThat(found.getBody().path("status").textValue()).isEqualTo("ACTIVE");
        assertThat(found.getBody().has("passwordHash")).isFalse();
    }

    @Test
    void requiresDirectoryPermissionAndKeepsAccountInputsWithinTheEmployeeBoundary() {
        var body = Map.of("customerNo", customerNo, "displayName", "模拟客户");
        assertError(call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, support("7202", "7001"), key, body),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, support("7204", "7001"), key, body),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, null, key, body),
                HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(call(HttpMethod.POST, DirectoryAdminController.USERS, admin(), key,
                        Map.of("username", username, "roleCode", "CUSTOMER")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(call(HttpMethod.PATCH, DirectoryAdminController.USERS + "/7201/status", admin(), key,
                        Map.of("status", "INACTIVE")), HttpStatus.CONFLICT, "SELF_DEACTIVATION_FORBIDDEN");
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, String token, String requestKey, Object body) {
        var headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (requestKey != null) {
            headers.set("Idempotency-Key", requestKey);
        }
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return client.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private static String admin() {
        return support("7201", "7001");
    }

    private static String support(String actor, String customer) {
        return TOKENS.issue(SupportCredentials.AUDIENCE, actor, Map.of("customer_id", customer));
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().path("code").textValue()).isEqualTo(code);
    }

    @Test
    void rejectsClientAssignedCustomerIdentity() {
        assertError(call(HttpMethod.POST, DirectoryAdminController.CUSTOMERS, admin(), key, Map.of("customerNo", customerNo, "displayName", "数据隔离", "id", "7001")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
