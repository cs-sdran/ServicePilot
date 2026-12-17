package com.servicepilot.product;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
@ActiveProfiles({"mysql", "catalog-http", "catalog-write-http", "order-write-http", "order-http"})
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_ORDER_WRITE_IT_URL", matches = "jdbc:mysql:.*")
class ProductWriteHttpTest {

    private static final String ISSUER = "https://servicepilot.test/product-write";
    private static final TestJwtIssuer TOKENS = new TestJwtIssuer(ISSUER);

    private final String key = "product-write-" + UUID.randomUUID();
    private final String sku = "IT-CATALOG-" + UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    private final List<String> createdOrders = new ArrayList<>();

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
        registry.add("servicepilot.security.catalog-writer-ids", () -> "7201, 7203, 7204, 7205");
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_ORDER_WRITE_IT_URL"));
    }

    @BeforeEach
    void useAnHttpClientWithPatchSupport() {
        client.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    @AfterEach
    void removeTestData() {
        for (String order : createdOrders) {
            jdbc.update("DELETE FROM order_item WHERE order_id = (SELECT id FROM orders WHERE order_no = ?)", order);
            jdbc.update("DELETE FROM orders WHERE order_no = ?", order);
        }
        jdbc.update("DELETE FROM idempotency_record WHERE idempotency_key LIKE CONCAT(?, '%')", key);
        jdbc.update("DELETE FROM product WHERE sku = ?", sku);
    }

    @Test
    void createsAnActiveProductThatCanBeLookedUpBySku() {
        var created = create(support("7201"), key, product(" " + sku.toLowerCase(Locale.ROOT) + " "));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var item = created.getBody();
        assertThat(item.path("productId").textValue()).matches("[1-9][0-9]*");
        assertThat(item.path("sku").textValue()).isEqualTo(sku);
        assertThat(item.path("name").textValue()).isEqualTo("模拟新商品");
        assertThat(item.path("model").textValue()).isEqualTo("IT-MODEL");
        assertThat(item.path("status").textValue()).isEqualTo("ACTIVE");

        var read = readProduct();
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody().path("productId")).isEqualTo(item.path("productId"));
    }

    @Test
    void replaysTheOriginalCreationAndDistinguishesKeyConflictFromSkuConflict() {
        String token = support("7201");
        var first = create(token, key, product(sku));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var replay = create(token, key, Map.of("sku", sku, "name", "模拟新商品", "model", "IT-MODEL"));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");

        assertError(create(token, key, Map.of("sku", sku, "name", "其他名称", "model", "IT-MODEL")),
                HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
        assertError(create(token, key + "-new", product(sku)), HttpStatus.CONFLICT, "PRODUCT_SKU_ALREADY_EXISTS");
        assertThat(countProducts()).isEqualTo(1);
    }

    @Test
    void requiresAWriterGrantAndAnEnabledSupportAccount() {
        assertError(create(null, key, product(sku)), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(create(support("7202"), key, product(sku)), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(create(support("7203"), key, product(sku)), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(create(support("7204"), key, product(sku)), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertThat(countProducts()).isZero();
    }

    @Test
    void rejectsInvalidFieldsAndMissingKeys() {
        String token = support("7201");
        assertError(create(token, null, product(sku)), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(create(token, key, Map.of("sku", sku, "name", "", "model", "IT-MODEL")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(create(token, key, Map.of("sku", sku, "name", "Name", "model", "A".repeat(65))),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(create(token, key, Map.of("sku", sku, "name", "Name", "model", "Model\n")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(create(token, key, Map.of("sku", sku, "name", "Name", "status", "INACTIVE")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(countProducts()).isZero();
    }

    @Test
    void allowsOnlyOneWriterToCreateTheSameSkuConcurrently() throws Exception {
        String firstToken = support("7201");
        String secondToken = support("7205");
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return create(firstToken, key, product(sku));
            });
            var second = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return create(secondToken, key + "-second", product(sku));
            });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertThat(List.of(a.getStatusCode(), b.getStatusCode()))
                    .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
            assertError(a.getStatusCode() == HttpStatus.CONFLICT ? a : b, HttpStatus.CONFLICT, "PRODUCT_SKU_ALREADY_EXISTS");
        }
        assertThat(countProducts()).isEqualTo(1);
    }

    @Test
    void keepsTheOriginalOrderSnapshotAndUsesTheEditedCatalogForNewOrders() {
        String token = support("7201");
        String productId = addProduct(token);
        String originalOrder = addOrder(token, key + "-first-order", productId);

        var edited = edit(productId, token, key + "-edit", Map.of("name", "  新目录名称  ", "model", "MODEL-V2"));
        assertThat(edited.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(edited.getBody().path("productId").textValue()).isEqualTo(productId);
        assertThat(edited.getBody().path("sku").textValue()).isEqualTo(sku);
        assertThat(edited.getBody().path("status").textValue()).isEqualTo("ACTIVE");
        assertThat(readProduct().getBody().path("name").textValue()).isEqualTo("新目录名称");

        var oldItem = orderItem(originalOrder);
        assertThat(oldItem.path("productName").textValue()).isEqualTo("模拟新商品");
        assertThat(oldItem.path("model").textValue()).isEqualTo("IT-MODEL");
        var newItem = orderItem(addOrder(token, key + "-second-order", productId));
        assertThat(newItem.path("productName").textValue()).isEqualTo("新目录名称");
        assertThat(newItem.path("model").textValue()).isEqualTo("MODEL-V2");
        assertThat(oldItem.path("productId")).isEqualTo(newItem.path("productId"));
    }

    @Test
    void replaysAnOldEditWithoutOverwritingTheLatestCatalogDetails() {
        String token = support("7201");
        String productId = addProduct(token);
        var first = edit(productId, token, key + "-edit", Map.of("name", "名称一"));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("model").textValue()).isEqualTo("IT-MODEL");
        assertThat(edit(productId, token, key + "-next", Map.of("name", "名称二", "model", "V2")).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        var replay = edit(productId, token, key + "-edit", Map.of("name", " 名称一 "));
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(readProduct().getBody().path("name").textValue()).isEqualTo("名称二");
        assertError(edit(productId, token, key + "-edit", Map.of("name", "名称一", "model", "V2")),
                HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void appliesConcurrentEditsToDifferentFieldsWithoutLosingEitherChange() throws Exception {
        String firstToken = support("7201");
        String secondToken = support("7205");
        String productId = addProduct(firstToken);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return edit(productId, firstToken, key + "-name", Map.of("name", "并发改名"));
            });
            var second = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return edit(productId, secondToken, key + "-model", Map.of("model", "CONCURRENT"));
            });
            assertThat(first.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(second.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        var latest = readProduct().getBody();
        assertThat(latest.path("name").textValue()).isEqualTo("并发改名");
        assertThat(latest.path("model").textValue()).isEqualTo("CONCURRENT");
    }

    @Test
    void rejectsEditsWithoutWritePermissionOrWithUnsupportedFields() {
        String token = support("7201");
        String productId = addProduct(token);
        var rename = Map.<String, Object>of("name", "尝试改名");
        assertError(edit(productId, null, key, rename), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertError(edit(productId, support("7202"), key, rename), HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(edit(productId, token, null, rename), HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(edit("999999", token, key, rename), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        assertError(edit("invalid", token, key, rename), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(edit(productId, token, key, Map.of()), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(edit(productId, token, key, Map.of("model", "   ")), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        var explicitNull = new HashMap<String, Object>();
        explicitNull.put("name", null);
        assertError(edit(productId, token, key, explicitNull), HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(edit(productId, token, key, Map.of("name", "New", "sku", "OTHER")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertError(edit(productId, token, key, Map.of("status", "INACTIVE")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(readProduct().getBody().path("name").textValue()).isEqualTo("模拟新商品");
    }

    @Test
    void deactivationBlocksNewOrdersAndCanBeReversedWithoutRewritingHistory() {
        String token = support("7201");
        String productId = addProduct(token);
        String originalOrder = addOrder(token, key + "-first-order", productId);
        var inactive = setStatus(productId, token, key + "-disable", "INACTIVE");
        assertThat(inactive.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inactive.getBody().path("status").textValue()).isEqualTo("INACTIVE");
        assertError(readProduct(), HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND");
        var details = client.exchange(ProductWriteController.DETAILS_PATH, HttpMethod.GET,
                new HttpEntity<>(writeHeaders(token, null)), JsonNode.class, productId);
        assertThat(details.getBody().path("status").textValue()).isEqualTo("INACTIVE");
        assertError(placeOrder(token, key + "-blocked", productId), HttpStatus.UNPROCESSABLE_ENTITY,
                "ORDER_PRODUCT_UNAVAILABLE");
        assertThat(orderItem(originalOrder).path("productName").textValue()).isEqualTo("模拟新商品");

        assertError(setStatus(productId, support("7202"), key + "-enable", "ACTIVE"),
                HttpStatus.FORBIDDEN, "FORBIDDEN");
        assertError(setStatus(productId, token, key + "-invalid", "DELETED"),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
        assertThat(setStatus(productId, token, key + "-enable", "ACTIVE").getStatusCode()).isEqualTo(HttpStatus.OK);
        var replay = setStatus(productId, token, key + "-disable", "INACTIVE");
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(readProduct().getStatusCode()).isEqualTo(HttpStatus.OK);
        addOrder(token, key + "-next-order", productId);
    }

    private ResponseEntity<JsonNode> setStatus(String productId, String token, String requestKey, String status) {
        return client.exchange(ProductWriteController.STATUS_PATH, HttpMethod.PATCH,
                new HttpEntity<>(Map.of("status", status), writeHeaders(token, requestKey)), JsonNode.class, productId);
    }

    private String addProduct(String token) {
        var created = create(token, key + "-product", product(sku));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return created.getBody().path("productId").textValue();
    }

    private ResponseEntity<JsonNode> readProduct() {
        var headers = new HttpHeaders();
        headers.setBearerAuth(support("7202"));
        return client.exchange(ProductCatalogController.PATH + "?sku={sku}", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class, sku);
    }

    private String addOrder(String token, String requestKey, String productId) {
        var response = placeOrder(token, requestKey, productId);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orderNo = response.getBody().path("orderNo").textValue();
        createdOrders.add(orderNo);
        return orderNo;
    }

    private ResponseEntity<JsonNode> placeOrder(String token, String requestKey, String productId) {
        var body = Map.of("items", List.of(Map.of("productId", productId, "quantity", 1)));
        return client.exchange("/api/v1/support/orders", HttpMethod.POST,
                new HttpEntity<>(body, writeHeaders(token, requestKey)), JsonNode.class);
    }

    private JsonNode orderItem(String orderNo) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(TOKENS.issue("servicepilot-customer", "7001", Map.of()));
        var response = client.exchange("/api/v1/orders/{orderNo}", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class, orderNo);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().path("items").get(0);
    }

    private int countProducts() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM product WHERE sku = ?", Integer.class, sku);
    }

    private ResponseEntity<JsonNode> create(String token, String requestKey, Map<String, String> body) {
        return client.exchange(ProductWriteController.PATH, HttpMethod.POST,
                new HttpEntity<>(body, writeHeaders(token, requestKey)), JsonNode.class);
    }

    private ResponseEntity<JsonNode> edit(String productId, String token, String requestKey, Map<String, Object> body) {
        return client.exchange(ProductWriteController.DETAILS_PATH, HttpMethod.PATCH,
                new HttpEntity<>(body, writeHeaders(token, requestKey)), JsonNode.class, productId);
    }

    private static HttpHeaders writeHeaders(String token, String requestKey) {
        var headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (requestKey != null) {
            headers.set("Idempotency-Key", requestKey);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static Map<String, String> product(String sku) {
        return Map.of("sku", sku, "name", " 模拟新商品 ", "model", "IT-MODEL");
    }

    private static String support(String actor) {
        return TOKENS.issue(SupportCredentials.AUDIENCE, actor, Map.of("customer_id", "7001"));
    }

    private static void assertError(ResponseEntity<JsonNode> response, HttpStatus status, String code) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getBody().path("code").textValue()).isEqualTo(code);
    }

    @Test
    void rejectsInjectedLifecycleState() {
        assertError(create(support("7201"), key, Map.of("sku", sku, "model", "IT-MODEL", "name", "显示器", "status", "ACTIVE")),
                HttpStatus.BAD_REQUEST, "VALIDATION_FAILED");
    }

}
