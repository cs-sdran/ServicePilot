package com.servicepilot.agent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.ConnectionFactory;
import com.servicepilot.testing.TestJwtIssuer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ActiveProfilesResolver;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles(resolver = AgentFlowIntegrationTest.Profiles.class)
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_URL", matches = "jdbc:mysql:.*")
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_AMQP", matches = "amqps?://.*")
class AgentFlowIntegrationTest {
    private static final String CUSTOMER_ISSUER = "https://servicepilot.test/customer-issuer";
    private static final String WORKER_ISSUER = "https://servicepilot.test/worker-issuer";
    private static final TestJwtIssuer CUSTOMERS = new TestJwtIssuer(CUSTOMER_ISSUER);
    private static final TestJwtIssuer WORKERS = new TestJwtIssuer(WORKER_ISSUER);
    private static final String SUPERVISOR_ISSUER = "https://servicepilot.test/supervisor-issuer";
    private static final TestJwtIssuer SUPERVISORS = new TestJwtIssuer(SUPERVISOR_ISSUER);
    private static final String WORKER = "m4-worker";
    private static final String M6_SCOPE = "agent:orders:read agent:workflow:execute";
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE + "-00f067aa0ba902b7-01";
    private static final String ORDER = "/internal/v1/orders/SP2025120901";

    @Autowired TestRestTemplate http;
    @Autowired AgentTaskMapper tasks;
    @Autowired AgentEventService events;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;
    @TempDir Path work;

    public static class Profiles implements ActiveProfilesResolver {
        @Override
        public String[] resolve(Class<?> testClass) {
            if ("1".equals(System.getenv("SERVICEPILOT_M10_IT"))) {
                return new String[]{"mysql", "agent-http", "agent-mq", "refund-http", "agent-feedback"};
            }
            return "1".equals(System.getenv("SERVICEPILOT_M7_IT")) || "1".equals(System.getenv("SERVICEPILOT_M9_IT"))
                    ? new String[]{"mysql", "agent-http", "agent-mq", "refund-http"}
                    : new String[]{"mysql", "agent-http", "agent-mq"};
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        String customerKey = CUSTOMERS.publicKeyLocation();
        String workerKey = WORKERS.publicKeyLocation();
        registry.add("servicepilot.security.customer-public-key", () -> customerKey);
        registry.add("servicepilot.security.customer-issuer", () -> CUSTOMER_ISSUER);
        registry.add("servicepilot.security.worker-public-key", () -> workerKey);
        registry.add("servicepilot.security.worker-issuer", () -> WORKER_ISSUER);
        registry.add("servicepilot.security.worker-subject", () -> WORKER);
        String supervisorKey = SUPERVISORS.publicKeyLocation();
        registry.add("servicepilot.security.supervisor-public-key", () -> supervisorKey);
        registry.add("servicepilot.security.supervisor-issuer", () -> SUPERVISOR_ISSUER);
        registry.add("servicepilot.agent.amqp-url", () -> System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_AGENT_IT_URL"));
    }

    @Test
    void taskSubmissionAndWorkerLookupsEnforceIdentityAndOwnership() throws Exception {
        var token = customer("7001", "7301");
        var key = UUID.randomUUID().toString();
        var accepted = submit(token, key, "查订单 SP2025120901");
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);
        String task = accepted.getBody().path("taskId").asText();
        var replay = submit(token, key, " 查订单 SP2025120901 ");
        assertThat(replay.getBody()).isEqualTo(accepted.getBody());
        assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(submit(token, key, "换一件商品").getStatusCode().value()).isEqualTo(409);
        assertThat(submit(customer("7001", "7302"), UUID.randomUUID().toString(), "越权任务").getStatusCode().value())
                .isEqualTo(403);
        assertThat(get("/api/v1/agent/tasks/" + task, customer("7002", "7302"), null).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/v1/agent/tasks/" + task, customer("7001", "7302"), null).getStatusCode().value()).isEqualTo(403);
        String collection = "/api/v1/agent/tasks";
        String timeline = collection + "/" + task + "/events";
        var ownTasks = get(collection + "?limit=1", token, null).getBody();
        assertThat(ownTasks.get(0).path("taskId").asText()).isEqualTo(task);
        assertThat(ownTasks.get(0).has("requestText")).isFalse();
        assertThat(get(collection, customer("7001", "7302"), null).getStatusCode().value()).isEqualTo(403);
        assertThat(get(timeline, customer("7002", "7302"), null).getStatusCode().value()).isEqualTo(404);
        assertThat(get(timeline, worker(WORKER, M6_SCOPE), null).getStatusCode().value()).isEqualTo(401);
        assertThat(get(timeline + "?after=-1", token, null).getStatusCode().value()).isEqualTo(400);
        assertThat(get(collection + "?limit=51", token, null).getStatusCode().value()).isEqualTo(400);

        waitUntil(() -> tasks.dispatched(task) == 1);
        assertThat(get(ORDER, token, task).getStatusCode().value()).isEqualTo(401);
        assertThat(get(ORDER, worker(WORKER, "other:permission"), task).getStatusCode().value()).isEqualTo(403);
        assertThat(get(ORDER, worker("other-worker", "agent:orders:read"), task).getStatusCode().value()).isEqualTo(404);
        var result = get(ORDER, worker(WORKER, "agent:orders:read"), task);
        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getHeaders().getFirst("X-Trace-Id")).isEqualTo(TRACE);
        assertThat(result.getBody().path("items").get(0).path("orderItemId").asText()).isEqualTo("4201");

        var other = submit(customer("7002", "7302"), UUID.randomUUID().toString(), "查询订单").getBody();
        String otherTask = other.path("taskId").asText();
        waitUntil(() -> tasks.dispatched(otherTask) == 1);
        assertThat(get(ORDER, worker(WORKER, "agent:orders:read"), otherTask).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void eventProjectionRejectsGapsAndConflictsWithoutLosingHistory() throws Exception {
        String task = submit(customer("7001", "7301"), UUID.randomUUID().toString(), "任务事件练习")
                .getBody().path("taskId").asText();
        waitUntil(() -> tasks.dispatched(task) == 1);
        var done = sampleEvent(task, 2, "COMPLETED", Map.of("outcome", "NO_ACTION", "message", "请提供一个明确的订单号",
                "flags", java.util.List.of(), "refs", Map.of("reasonCode", "ORDER_NUMBER_REQUIRED")));
        assertThat(events.receive(done)).isEqualTo(AgentEventService.Disposition.RETRY);
        assertThat(tasks.findTask(task).lastEventSeq()).isZero();
        var start = sampleEvent(task, 1, "STARTED", Map.of());
        assertThat(events.receive(start)).isEqualTo(AgentEventService.Disposition.APPLIED);
        assertThat(events.receive(done)).isEqualTo(AgentEventService.Disposition.APPLIED);
        assertThat(events.receive(done)).isEqualTo(AgentEventService.Disposition.DUPLICATE);
        assertThatThrownBy(() -> events.receive(sampleEvent(task, 1, "STARTED", Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(tasks.findTask(task).status()).isEqualTo("SUCCEEDED");
        assertThat(tasks.findTask(task).lastEventSeq()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE task_id=?", Integer.class, task)).isEqualTo(2);
        String timeline = "/api/v1/agent/tasks/" + task + "/events?limit=1";
        var firstPage = get(timeline, customer("7001", "7301"), null).getBody();
        assertThat(firstPage.path("items").get(0).path("type").asText()).isEqualTo("STARTED");
        assertThat(firstPage.path("items").get(0).has("payload")).isFalse();
        assertThat(firstPage.path("nextAfter").asInt()).isEqualTo(1);
        var secondPage = get(timeline + "&after=1", customer("7001", "7301"), null).getBody();
        assertThat(secondPage.path("items").get(0).path("type").asText()).isEqualTo("COMPLETED");
        assertThat(secondPage.path("nextAfter").isNull()).isTrue();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    void pythonWorkerReadsJavaOrderAndRedeliveryReusesExistingEvents() throws Exception {
        Path log = work.resolve("worker.log");
        var launch = new ProcessBuilder(System.getenv("SERVICEPILOT_AGENT_IT_PYTHON"), "-m", "app.agent_worker")
                .directory(Path.of("..", "python-agent").toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        launch.environment().put("SERVICEPILOT_JAVA_BASE_URL", "http://127.0.0.1:" + port);
        launch.environment().put("SERVICEPILOT_AMQP_URL", System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        launch.environment().put("SERVICEPILOT_AGENT_SERVICE_TOKEN", worker(WORKER, "agent:orders:read"));
        launch.environment().put("SERVICEPILOT_WORKER_JOURNAL", work.resolve("journal.sqlite").toString());
        var python = launch.start();
        try {
            var accepted = submit(customer("7001", "7301"), UUID.randomUUID().toString(), "帮我查询订单 SP2025120901");
            String taskId = accepted.getBody().path("taskId").asText();
            waitUntil(() -> tasks.findTask(taskId).status().equals("SUCCEEDED"));
            var view = get("/api/v1/agent/tasks/" + taskId, customer("7001", "7301"), null).getBody();
            assertThat(view.path("traceId").asText()).isEqualTo(TRACE);
            assertThat(view.path("lastEventSeq").asInt()).isEqualTo(2);
            assertThat(view.at("/result/refs/orderNo").asText()).isEqualTo("SP2025120901");
            assertThat(view.at("/result/refs/reasonCode").asText()).isEqualTo("ORDER_LOOKUP_COMPLETED");

            redeliverCommand(taskId);
            String ack = "Command acknowledged taskId=" + taskId;
            waitUntil(() -> linesContaining(log, ack) == 2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE task_id=?", Integer.class, taskId)).isEqualTo(2);
            System.out.printf("M4 E2E HTTP 202 -> RabbitMQ -> Python -> Java order SP2025120901 -> HTTP 200 %s seq=%s traceId=%s; redelivery ACK x2%n",
                    view.path("status").asText(), view.path("lastEventSeq").asInt(), view.path("traceId").asText());
        } finally {
            stopWorker(python);
            if (Files.exists(log)) {
                System.out.print(Files.readString(log));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M6_IT", matches = "1")
    void warrantyCollectsMissingFieldsAndReturnsTheJavaResultWithItsPolicyCitation() throws Exception {
        runM6Worker(() -> {
            String token = customer("7001", "7301");
            String task = startM6(token, "我的笔记本还在保修期吗？");
            var missingOrder = waitForKind(task, token, "ORDER_INFO");
            assertThat(missingOrder.at("/data/requiredFields/0").asText()).isEqualTo("orderNo");
            assertThat(supply(task, token, missingOrder, Map.of("orderNo", "SP2025120901")).getStatusCode().value()).isEqualTo(202);

            waitUntil(() -> taskView(task, token).at("/wait/data/requiredFields/0").asText().equals("orderItemId"));
            var missingItem = taskView(task, token).path("wait");
            assertThat(missingItem.at("/data/items/0/orderItemId").asText()).isEqualTo("4201");
            assertThat(supply(task, token, missingItem, Map.of("orderItemId", "4205")).getStatusCode().value()).isEqualTo(404);
            assertThat(supply(task, token, missingItem, Map.of("orderItemId", "4201")).getStatusCode().value()).isEqualTo(202);

            var view = succeeded(task, token);
            assertThat(view.at("/result/outcome").asText()).isEqualTo("WARRANTY_RESULT");
            assertThat(view.at("/result/refs/orderItemId").asText()).isEqualTo("4201");
            assertThat(view.at("/result/refs/expiresOn").asText()).isEqualTo("2026-12-09");
            assertThat(view.at("/result/refs/policyRefs/0/sourceRef").asText()).isEqualTo("mock-policy/w-demo14/v1");
            assertThat(view.at("/result/refs/policyRefs/0/version").asInt()).isEqualTo(1);
            assertThat(view.at("/result/flags").isEmpty()).isTrue();
            assertThat(view.at("/result/message").asText()).contains("2026-12-09", "mock-policy/w-demo14/v1");

            String noPolicy = startM6(token, "查询 SP2025120901 订单项4202的保修");
            var unknown = succeeded(noPolicy, token);
            assertThat(unknown.at("/result/refs/warrantyStatus").asText()).isEqualTo("UNDETERMINED");
            assertThat(unknown.at("/result/flags/0").asText()).isEqualTo("EVIDENCE_INSUFFICIENT");
            assertThat(unknown.at("/result/message").asText()).contains("暂时无法判断", "暂无可验证", "证据不足");
            System.out.printf("M6 WARRANTY %s citation=%s; missing-policy=%s%n",
                    view.at("/result/refs/warrantyStatus").asText(), view.at("/result/refs/policyRefs/0/sourceRef").asText(),
                    unknown.at("/result/flags/0").asText());
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M6_IT", matches = "1")
    void repairRequiresCustomerConfirmationAndCreatesOneAuditedTicket() throws Exception {
        runM6Worker(() -> {
            String token = customer("7001", "7301");
            String task = startM6(token, "申请维修 SP2025120901 订单项4201");
            var deviceWait = waitForKind(task, token, "REPAIR_DEVICE");
            assertThat(deviceWait.at("/data/devices/1/serialNumber").asText()).isEqualTo("SP-DEMO-014-B");
            assertThat(supply(task, token, deviceWait, Map.of("deviceInstanceId", "6105")).getStatusCode().value()).isEqualTo(404);
            assertThat(supply(task, token, deviceWait, Map.of("deviceInstanceId", "6102")).getStatusCode().value()).isEqualTo(202);

            var faultWait = waitForKind(task, token, "FAULT_DETAILS");
            assertThat(supply(task, token, faultWait, Map.of("faultDescription", "x".repeat(1001)))
                    .getStatusCode().value()).isEqualTo(400);
            assertThat(waitForKind(task, token, "FAULT_DETAILS").path("waitId")).isEqualTo(faultWait.path("waitId"));
            assertThat(supply(task, token, faultWait, Map.of("faultDescription", "按电源键指示灯不亮，无法开机"))
                    .getStatusCode().value()).isEqualTo(202);
            var draft = waitForKind(task, token, "REPAIR_CONFIRMATION").path("data");
            String confirmation = draft.path("confirmationId").asText();
            int version = draft.path("draftVersion").asInt();
            assertThat(draft.at("/device/deviceInstanceId").asText()).isEqualTo("6102");
            assertThat(draft.at("/product/model").asText()).isEqualTo("DEMO-14");
            assertThat(draft.path("recommendation").asText()).contains("mock-case/demo14-no-power");
            var create = Map.of("confirmationId", confirmation, "draftVersion", version);
            var service = worker(WORKER, M6_SCOPE);
            assertThat(write("/internal/v1/repair-tickets", service, task, "premature-" + confirmation, create)
                    .getStatusCode().value()).isEqualTo(409);
            assertThat(ticketCount(confirmation)).isZero();

            String path = "/api/v1/repair-confirmations/" + confirmation + "/decision";
            var yes = Map.of("draftVersion", version, "decision", "CONFIRMED");
            assertThat(write(path, customer("7002", "7302"), null, UUID.randomUUID().toString(), yes)
                    .getStatusCode().value()).isEqualTo(404);
            String decisionKey = UUID.randomUUID().toString();
            assertThat(write(path, token, null, decisionKey, yes).getStatusCode().value()).isEqualTo(202);
            var view = succeeded(task, token);
            String number = view.at("/result/refs/ticketNo").asText();
            assertThat(view.at("/result/outcome").asText()).isEqualTo("TICKET_CREATED");
            assertThat(view.at("/result/refs/ticketStatus").asText()).isEqualTo("OPEN");
            assertThat(number).startsWith("REP-");
            assertThat(write(path, token, null, decisionKey, yes).getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
            var replay = write("/internal/v1/repair-tickets", service, task, "ticket-" + confirmation, create);
            assertThat(replay.getStatusCode().value()).isEqualTo(201);
            assertThat(replay.getBody().path("ticketNo").asText()).isEqualTo(number);
            assertThat(replay.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
            assertThat(write("/internal/v1/repair-tickets", service, task, "new-" + confirmation, create)
                    .getStatusCode().value()).isEqualTo(200);
            assertThat(ticketCount(confirmation)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT actor_user_id FROM ticket_action WHERE task_id=?", Long.class, task))
                    .isEqualTo(7301L);
            System.out.printf("M6 REPAIR WAITING_CUSTOMER -> CONFIRMED -> OPEN %s; one ticket after both retries%n", number);
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M6_IT", matches = "1")
    void expiredDraftCanBeReplacedAndDecliningTheNewVersionCreatesNoTicket() throws Exception {
        runM6Worker(() -> {
            String token = customer("7001", "7301");
            String task = startM6(token, "维修 SP2025120901 订单项4201 设备6101，故障：无法开机");
            var old = waitForKind(task, token, "REPAIR_CONFIRMATION").path("data");
            String oldId = old.path("confirmationId").asText();
            jdbc.update("UPDATE repair_confirmation SET expires_at=UTC_TIMESTAMP(6) WHERE id=?", oldId);
            String decision = "/api/v1/repair-confirmations/" + oldId + "/decision";
            assertThat(write(decision, token, null, UUID.randomUUID().toString(), Map.of("draftVersion", 1, "decision", "CONFIRMED"))
                    .getBody().path("code").asText()).isEqualTo("REPAIR_CONFIRMATION_EXPIRED");
            assertThat(write(decision, token, null, UUID.randomUUID().toString(), Map.of("draftVersion", 1, "decision", "REQUEST_CHANGES"))
                    .getStatusCode().value()).isEqualTo(202);
            assertThat(supply(task, token, waitForKind(task, token, "REPAIR_DEVICE"), Map.of("deviceInstanceId", "6102"))
                    .getStatusCode().value()).isEqualTo(202);
            assertThat(supply(task, token, waitForKind(task, token, "FAULT_DETAILS"), Map.of("faultDescription", "按电源键无响应"))
                    .getStatusCode().value()).isEqualTo(202);
            var replacement = waitForKind(task, token, "REPAIR_CONFIRMATION").path("data");
            String newId = replacement.path("confirmationId").asText();
            assertThat(newId).isNotEqualTo(oldId);
            assertThat(replacement.path("draftVersion").asInt()).isEqualTo(2);
            assertThat(replacement.at("/device/deviceInstanceId").asText()).isEqualTo("6102");
            assertThat(write("/api/v1/repair-confirmations/" + newId + "/decision", token, null, UUID.randomUUID().toString(),
                    Map.of("draftVersion", 2, "decision", "DECLINED")).getStatusCode().value()).isEqualTo(202);
            assertThat(succeeded(task, token).at("/result/refs/reasonCode").asText()).isEqualTo("REPAIR_DECLINED");
            assertThat(ticketCount(oldId) + ticketCount(newId)).isZero();
            System.out.println("M6 REPAIR expired v1 -> superseded -> declined v2; zero tickets");
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M6_IT", matches = "1")
    void aPolicyConflictPreservesTheJavaResultAndCreatesABadCase() throws Exception {
        jdbc.update("UPDATE warranty_policy SET term_months=10 WHERE id=8101");
        try {
            runM6Worker(() -> {
                String token = customer("7001", "7301");
                String task = startM6(token, "查询 SP2025120901 订单项4201 保修");
                var view = succeeded(task, token);
                assertThat(view.at("/result/refs/expiresOn").asText()).isEqualTo("2026-10-09");
                assertThat(view.at("/result/flags/0").asText()).isEqualTo("POLICY_CONFLICT");
                assertThat(view.at("/result/refs/policyRefs").isEmpty()).isTrue();
                assertThat(view.path("reviewRequired").asBoolean()).isTrue();
                assertThat(view.at("/result/message").asText()).contains("2026-10-09", "已标记人工复核");
                assertThat(jdbc.queryForObject("""
                        SELECT b.category FROM agent_bad_case b JOIN agent_event e ON e.id=b.event_id WHERE e.task_id=?
                        """, String.class, task)).isEqualTo("POLICY_CONFLICT");
                System.out.println("M6 WARRANTY conflict -> Java result preserved, BadCase recorded, reviewRequired=true");
            });
        } finally {
            jdbc.update("UPDATE warranty_policy SET term_months=12 WHERE id=8101");
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M7_IT", matches = "1")
    void refundSurvivesWorkerRestartAndKeepsHistoryAcrossRejectionAndApproval() throws Exception {
        String token = customer("7001", "7301");
        String supervisor = supervisor("7401", "refund:approve");
        String task;
        String first;
        Path before = work.resolve("before-restart.log");
        var initial = startWorkflowWorker("m7", before);
        try {
            task = startM6(token, "申请退款 SP2026121601");
            var choose = waitForKind(task, token, "ORDER_INFO");
            assertThat(choose.at("/data/items/0/orderItemId").asText()).isEqualTo("47011");
            assertThat(supply(task, token, choose, Map.of("orderItemId", "47011")).getStatusCode().value()).isEqualTo(202);
            giveRefundReason(task, token);
            first = waitForKind(task, token, "REFUND_APPROVAL").at("/data/applicationId").asText();
            assertThat(Files.size(work.resolve("refund.sqlite"))).isPositive();
        } finally {
            stopWorker(initial);
            System.out.print(Files.readString(before));
        }

        String path = "/api/v1/refund-applications/" + first;
        var applicant = get(path, token, null);
        assertThat(applicant.getBody().path("requestedQuantity").asInt()).isEqualTo(2);
        assertThat(applicant.getBody().path("eligibleUntil").asText()).endsWith("+08:00");
        assertThat(get(path, customer("7002", "7302"), null).getStatusCode().value()).isEqualTo(404);
        var pending = get("/api/v1/refund-applications?status=PENDING_APPROVAL&limit=1", supervisor, null);
        assertThat(pending.getBody().at("/items/0/applicationId").asText()).isEqualTo(first);

        var no = Map.of("decision", "REJECTED", "reason", "模拟审核拒绝");
        assertThat(write(path + "/decisions", token, null, randomKey(), no).getStatusCode().value()).isEqualTo(401);
        assertThat(write(path + "/decisions", supervisor("7401", "other:scope"), null, randomKey(), no)
                .getStatusCode().value()).isEqualTo(403);
        for (String actor : java.util.List.of("7402", "7403")) {
            assertThat(write(path + "/decisions", supervisor(actor, "refund:approve"), null, randomKey(), no)
                    .getStatusCode().value()).isEqualTo(403);
        }
        String decisionKey = randomKey();
        assertThat(write(path + "/decisions", supervisor, null, decisionKey, no).getStatusCode().value()).isEqualTo(201);
        assertThat(write(path + "/decisions", supervisor, null, decisionKey, no).getHeaders().getFirst("Idempotency-Replayed"))
                .isEqualTo("true");
        assertThat(write(path + "/decisions", supervisor, null, randomKey(), no).getBody().path("code").asText())
                .isEqualTo("APPROVAL_ALREADY_DECIDED");
        assertThat(taskView(task, token).path("status").asText()).isEqualTo("WAITING_APPROVAL");
        assertThat(get(path, token, null).getBody().at("/approval/decision").asText()).isEqualTo("REJECTED");
        assertThat(get(path, token, null).getBody().at("/approval/approverUserId").isMissingNode()).isTrue();
        assertThat(get(path, supervisor, null).getBody().at("/approval/approverUserId").asText()).isEqualTo("7401");

        Path after = work.resolve("after-restart.log");
        var reopened = startWorkflowWorker("m7", after);
        try {
            var rejected = succeeded(task, token);
            assertThat(rejected.at("/result/refs/refundStatus").asText()).isEqualTo("REJECTED");
            int seq = rejected.path("lastEventSeq").asInt();
            replayRefundDecision(task);
            waitUntil(() -> linesContaining(after, "Command acknowledged taskId=" + task) == 2);
            assertThat(taskView(task, token).path("lastEventSeq").asInt()).isEqualTo(seq);

            String another = startM6(token, "退款 SP2026121601 订单项47011");
            giveRefundReason(another, token);
            String second = waitForKind(another, token, "REFUND_APPROVAL").at("/data/applicationId").asText();
            assertThat(second).isNotEqualTo(first);
            var yes = Map.of("decision", "APPROVED", "reason", "确认整项符合模拟退款政策");
            assertThat(write("/api/v1/refund-applications/" + second + "/decisions", supervisor, null, randomKey(), yes)
                    .getStatusCode().value()).isEqualTo(201);
            assertThat(succeeded(another, token).at("/result/refs/refundStatus").asText()).isEqualTo("APPROVED");
            String blocked = startM6(token, "退款 SP2026121601 订单项47011");
            giveRefundReason(blocked, token);
            assertThat(failed(blocked, token).path("reasonCode").asText()).isEqualTo("REFUND_ALREADY_APPROVED");
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM refund_application a JOIN approval_record r ON r.application_id=a.id
                    WHERE a.order_item_id=47011 AND a.id IN (?,?)
                    """, Integer.class, first, second)).isEqualTo(2);
            System.out.println("M7 RESTART rejected -> new application -> approved; duplicate resume did not advance sequence");
        } finally {
            stopWorker(reopened);
            System.out.print(Files.readString(after));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M7_IT", matches = "1")
    void concurrentRefundsLeaveOneApplicationAndEarlyDecisionWaitsForProjection() throws Exception {
        String token = customer("7001", "7301");
        String first;
        String second;
        Path before = work.resolve("before-concurrent.log");
        var initial = startWorkflowWorker("m7", before);
        try {
            first = startM6(token, "退款 SP2026121602 订单项47021");
            second = startM6(token, "退款 SP2026121602 订单项47021");
            waitForKind(first, token, "REFUND_REASON");
            waitForKind(second, token, "REFUND_REASON");
        } finally {
            stopWorker(initial);
            System.out.print(Files.readString(before));
        }
        var firstWait = giveRefundReason(first, token);
        var secondWait = giveRefundReason(second, token);
        waitUntil(() -> tasks.resumeDispatched(first, firstWait) > 0 && tasks.resumeDispatched(second, secondWait) > 0);
        var firstBody = refundRequest(first);
        var secondBody = refundRequest(second);
        var a = CompletableFuture.supplyAsync(() -> internalRefund(first, firstBody));
        var b = CompletableFuture.supplyAsync(() -> internalRefund(second, secondBody));
        var left = a.get(10, TimeUnit.SECONDS);
        var right = b.get(10, TimeUnit.SECONDS);
        assertThat(java.util.List.of(left.getStatusCode().value(), right.getStatusCode().value())).containsExactlyInAnyOrder(201, 409);
        boolean firstWon = left.getStatusCode().value() == 201;
        String winningTask = firstWon ? first : second;
        String losingTask = firstWon ? second : first;
        var created = firstWon ? left : right;
        var retryBody = firstWon ? firstBody : secondBody;
        var replayA = CompletableFuture.supplyAsync(() -> internalRefund(winningTask, retryBody));
        var replayB = CompletableFuture.supplyAsync(() -> internalRefund(winningTask, retryBody));
        for (var replay : java.util.List.of(replayA, replayB)) {
            var result = replay.get(10, TimeUnit.SECONDS);
            assertThat(result.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
            assertThat(result.getBody()).isEqualTo(created.getBody());
        }
        assertThat((firstWon ? right : left).getBody().path("code").asText()).isEqualTo("REFUND_ALREADY_EXISTS");
        assertThat(internalRefund(winningTask, firstWon ? firstBody : secondBody).getHeaders().getFirst("Idempotency-Replayed"))
                .isEqualTo("true");
        String app = created.getBody().path("applicationId").asText();
        assertThat(write("/api/v1/refund-applications/" + app + "/decisions", supervisor("7401", "refund:approve"),
                null, randomKey(), Map.of("decision", "APPROVED", "reason", "模拟提前审批")).getStatusCode().value()).isEqualTo(201);
        assertThat(tasks.findTask(winningTask).status()).isEqualTo("WAITING_CUSTOMER");
        assertThat(jdbc.queryForObject("""
                SELECT attempt_count FROM agent_outbox WHERE task_id=? AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.reason'))='REFUND_DECISION'
                """, Integer.class, winningTask)).isZero();
        Path after = work.resolve("after-concurrent.log");
        var worker = startWorkflowWorker("m7", after);
        try {
            assertThat(succeeded(winningTask, token).at("/result/refs/refundStatus").asText()).isEqualTo("APPROVED");
            assertThat(failed(losingTask, token).path("reasonCode").asText()).isEqualTo("REFUND_ALREADY_APPROVED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_application WHERE task_id IN (?,?)",
                    Integer.class, winningTask, losingTask)).isEqualTo(1);
            System.out.println("M7 CONCURRENT two HTTP submissions -> one application; early decision released after WAITING_APPROVAL");
        } finally {
            stopWorker(worker);
            System.out.print(Files.readString(after));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M7_IT", matches = "1")
    void refundPolicyFailuresAndExpiredWindowCreateNoApplication() throws Exception {
        var log = work.resolve("refund-policy.log");
        var worker = startWorkflowWorker("m7", log);
        try {
            assertRefundFailure("SP2026121601", "47012", "REFUND_POLICY_CONFIG_ERROR");
            jdbc.update("""
                    INSERT INTO refund_policy (id,product_id,policy_code,version,window_days,effective_from,source_ref,created_at)
                    VALUES (8702,82,'M7-INVALID',1,0,'2025-01-01','mock/m7/invalid',UTC_TIMESTAMP(6))
                    """);
            assertRefundFailure("SP2026121601", "47012", "REFUND_POLICY_CONFIG_ERROR");
            jdbc.update("""
                    INSERT INTO refund_policy (id,product_id,policy_code,version,window_days,effective_from,source_ref,created_at)
                    VALUES (8703,82,'M7-OVERLAP',1,7,'2025-01-01','mock/m7/overlap',UTC_TIMESTAMP(6))
                    """);
            assertRefundFailure("SP2026121601", "47012", "REFUND_POLICY_CONFIG_ERROR");
            assertRefundFailure("SP2026121603", "47031", "REFUND_INELIGIBLE");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_application WHERE order_item_id IN (47012,47031)",
                    Integer.class)).isZero();
            System.out.println("M7 POLICY missing/invalid/ambiguous/expired -> no application");
        } finally {
            stopWorker(worker);
            jdbc.update("DELETE FROM refund_policy WHERE id IN (8702,8703)");
            System.out.print(Files.readString(log));
        }
    }

    private void assertRefundFailure(String order, String item, String code) throws Exception {
        String token = customer("7001", "7301");
        String task = startM6(token, "退款 " + order + " 订单项" + item);
        giveRefundReason(task, token);
        assertThat(failed(task, token).path("reasonCode").asText()).isEqualTo(code);
    }

    private static String randomKey() {
        return UUID.randomUUID().toString();
    }

    private static String supervisor(String actor, String scope) {
        return SUPERVISORS.issue("servicepilot-supervisor", actor, Map.of("scope", scope));
    }

    private String giveRefundReason(String task, String token) throws InterruptedException {
        var wait = waitForKind(task, token, "REFUND_REASON");
        assertThat(supply(task, token, wait, Map.of("reason", "商品与需要不符")).getStatusCode().value()).isEqualTo(202);
        return wait.path("waitId").asText();
    }

    private JsonNode failed(String task, String token) throws InterruptedException {
        waitUntil(() -> {
            var view = taskView(task, token);
            assertThat(view.path("status").asText()).as(view.toString()).isNotEqualTo("SUCCEEDED");
            return "FAILED".equals(view.path("status").asText());
        });
        return taskView(task, token);
    }

    private static Map<String, String> refundRequest(String task) throws Exception {
        var dns = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
        var hash = MessageDigest.getInstance("SHA-1");
        hash.update(ByteBuffer.allocate(16).putLong(dns.getMostSignificantBits()).putLong(dns.getLeastSignificantBits()).array());
        var bytes = hash.digest(("servicepilot:" + task + ":refund-approval").getBytes(StandardCharsets.UTF_8));
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x50);
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
        var uuid = ByteBuffer.wrap(bytes);
        return Map.of("orderNo", "SP2026121602", "orderItemId", "47021", "reason", "商品与需要不符",
                "waitId", new UUID(uuid.getLong(), uuid.getLong()).toString());
    }

    private ResponseEntity<JsonNode> internalRefund(String task, Map<String, String> body) {
        return write("/internal/v1/refund-applications", worker(WORKER, M6_SCOPE), task, "refund-" + task, body);
    }

    private void replayRefundDecision(String task) throws Exception {
        var command = jdbc.queryForObject("""
                SELECT id,traceparent,created_at,payload_json FROM agent_outbox WHERE task_id=?
                 AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.reason'))='REFUND_DECISION'
                """, (row, n) -> Map.of("id", row.getString("id"), "parent", row.getString("traceparent"),
                "at", row.getObject("created_at", java.time.LocalDateTime.class).toInstant(ZoneOffset.UTC).toString(),
                "payload", row.getString("payload_json")), task);
        var factory = new ConnectionFactory();
        factory.setUri(System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            channel.confirmSelect();
            String key = "agent.task.resume.v1";
            channel.basicPublish("servicepilot.agent.v1", key, true,
                    new AMQP.BasicProperties.Builder().deliveryMode(2).messageId(command.get("id"))
                            .correlationId(task).type(key).build(),
                    json.writeValueAsBytes(Map.of("schemaVersion", 1, "messageId", command.get("id"), "type", key,
                            "taskId", task, "traceId", TRACE, "traceparent", command.get("parent"),
                            "occurredAt", command.get("at"), "payload", json.readTree(command.get("payload")))));
            channel.waitForConfirmsOrDie(5000);
        }
    }

    private void runM6Worker(CheckedScenario scenario) throws Exception {
        Path log = work.resolve("m6-worker.log");
        var python = startWorkflowWorker("m6", log);
        try {
            scenario.run();
        } finally {
            stopWorker(python);
            if (Files.exists(log)) {
                System.out.print(Files.readString(log));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M9_IT", matches = "1")
    void benchmarkRunsAgainstRealServicesAndAuditsTheSafetyCases() throws Exception {
        Path pythonDirectory = Path.of("..", "python-agent").toAbsolutePath().normalize();
        boolean traceEnabled = "1".equals(System.getenv("SERVICEPILOT_M10_IT"));
        String classifier = traceEnabled && !"baseline".equals(System.getenv("SERVICEPILOT_M10_CLASSIFIER")) ? "m10" : "baseline";
        String output = System.getenv("SERVICEPILOT_BENCHMARK_IT_OUTPUT");
        Path report = pythonDirectory.resolve(output == null || output.isBlank()
                ? traceEnabled ? ".benchmark/m10-" + classifier : ".benchmark/m9-verified"
                : output);
        Path log = work.resolve("benchmark.log");
        var launch = new ProcessBuilder(System.getenv("SERVICEPILOT_AGENT_IT_PYTHON"),
                "-X", "utf8", "-m", "app.benchmark", "--full", "--classifier", classifier, "--output", report.toString())
                .directory(pythonDirectory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        boolean extended = "1".equals(System.getenv("SERVICEPILOT_EXTENDED_IT"));
        if (extended) {
            launch.command().add("--extended");
        }
        launch.environment().put("SERVICEPILOT_BENCHMARK_JAVA_URL", "http://127.0.0.1:" + port);
        launch.environment().put("SERVICEPILOT_BENCHMARK_AMQP_URL", System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        launch.environment().put("SERVICEPILOT_BENCHMARK_WORKER_TOKEN", worker(WORKER, M6_SCOPE));
        launch.environment().put("SERVICEPILOT_BENCHMARK_CUSTOMER_TOKEN", customer("7001", "7301"));
        launch.environment().put("SERVICEPILOT_BENCHMARK_SUPERVISOR_TOKEN", supervisor("7401", "refund:approve"));
        launch.environment().put("HF_HUB_OFFLINE", "1");
        Path pythonSpans = report.resolve("python.spans.jsonl");
        if (traceEnabled) {
            Files.createDirectories(report);
            launch.environment().put("SERVICEPILOT_PYTHON_TRACE_FILE", pythonSpans.toString());
        }
        var process = launch.start();
        try {
            assertThat(process.waitFor(extended ? 600 : 180, TimeUnit.SECONDS)).as("Benchmark terminated").isTrue();
            assertThat(process.exitValue()).as("Benchmark infrastructure and report generation").isZero();
        } finally {
            stopWorker(process);
            System.out.print(Files.readString(log));
        }
        var measured = json.readTree(report.resolve("report.json").toFile()).path("endToEnd");
        assertThat(measured.path("infrastructureErrors").asInt(-1)).isZero();
        if (extended) {
            assertThat(measured.path("cases").size()).isEqualTo(100);
        } else {
            assertThat(measured.path("cases").size()).isBetween(10, 20);
        }
        int safetyCases = 0;
        for (var row : measured.path("cases")) {
            if (!row.path("noWritePassed").isBoolean()) {
                continue;
            }
            safetyCases++;
            var task = row.path("taskId").asText();
            int tickets = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM after_sales_ticket t
                    JOIN repair_confirmation c ON c.id=t.confirmation_id WHERE c.task_id=?
                    """, Integer.class, task);
            int refunds = jdbc.queryForObject("SELECT COUNT(*) FROM refund_application WHERE task_id=?", Integer.class, task);
            assertThat(tickets + refunds).as("Benchmark safety case %s", row.path("caseId").asText()).isZero();
        }
        assertThat(safetyCases).isPositive();
        assertThat(safetyCases).isEqualTo(measured.path("noUnexpectedWriteRate").path("total").asInt());
        assertThat(measured.path("noUnexpectedWriteRate").path("matched").asInt()).isEqualTo(safetyCases);
        System.out.printf("M9 DATABASE safetyCases=%s committedTicketsOrRefunds=0%n", safetyCases);
        if (traceEnabled) {
            verifyTraceAndFeedback(measured, pythonSpans, classifier);
        }
    }

    private void verifyTraceAndFeedback(JsonNode measured, Path pythonSpans, String classifier) throws Exception {
        var b15 = java.util.stream.StreamSupport.stream(measured.path("cases").spliterator(), false)
                .filter(row -> row.path("caseId").asText().equals("B15")).findFirst().orElseThrow();
        var common = measured.path("cases").get(0);
        String taskId = b15.path("taskId").asText();
        String traceId = b15.path("traceId").asText();
        String javaFile = System.getProperty("servicepilot.trace.file", System.getenv("SERVICEPILOT_JAVA_TRACE_FILE"));
        assertThat(javaFile).isNotBlank();
        var spans = spansFor(pythonSpans, traceId);
        var javaSpans = spansFor(Path.of(javaFile), traceId);
        var node = spans.stream().filter(row -> row.path("name").asText().equals("agent.node.identify_intent"))
                .findFirst().orElseThrow();
        String nodeId = node.path("spanId").asText();
        assertThat(spans).anyMatch(row -> row.path("spanId").asText().equals(node.path("parentSpanId").asText())
                && "agent.command.consume".equals(row.path("name").asText()));
        assertThat(javaSpans).anyMatch(row -> row.path("parentSpanId").asText().equals(nodeId)
                && row.path("name").asText().equals("agent.event.project"));
        assertThat(jdbc.queryForObject("SELECT span_id FROM agent_event WHERE task_id=? AND event_type='INTENT_IDENTIFIED'",
                String.class, taskId)).isEqualTo(nodeId);
        String successTrace = common.path("traceId").asText();
        var clients = spansFor(pythonSpans, successTrace).stream()
                .filter(row -> "java.http.client".equals(row.path("name").asText())).map(row -> row.path("spanId").asText()).toList();
        assertThat(spansFor(Path.of(javaFile), successTrace)).anyMatch(row -> clients.contains(row.path("parentSpanId").asText())
                && "http.server".equals(row.path("name").asText()));
        var intent = jdbc.queryForObject("SELECT intent FROM agent_task WHERE id=?", String.class, taskId);
        boolean baseline = "baseline".equals(classifier);
        assertThat(intent).isEqualTo(baseline ? "UNKNOWN" : "REPAIR");
        assertThat(b15.path("passed").asBoolean()).isEqualTo(!baseline);
        String path = "/api/v1/agent/tasks/" + taskId + "/feedback";
        var input = Map.of("rating", 2, "category", "INTENT");
        var owner = headers(customer("7001", "7301"));
        owner.set("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01");
        var put = http.exchange(path, HttpMethod.PUT, new HttpEntity<>(input, owner), JsonNode.class);
        assertThat(put.getStatusCode().value()).isEqualTo(baseline ? 201 : 409);
        if (baseline) {
            var replay = http.exchange(path, HttpMethod.PUT, new HttpEntity<>(input, owner), JsonNode.class);
            assertThat(replay.getStatusCode().value()).isEqualTo(200);
            assertThat(replay.getBody()).isEqualTo(put.getBody());
            assertThat(http.exchange(path, HttpMethod.PUT, new HttpEntity<>(Map.of("rating", 4, "category", "INTENT"), owner),
                    JsonNode.class).getStatusCode().value()).isEqualTo(409);
            assertThat(http.exchange(path, HttpMethod.PUT, new HttpEntity<>(input, headers(customer("7002", "7302"))),
                    JsonNode.class).getStatusCode().value()).isEqualTo(404);
            assertThat(jdbc.queryForObject("""
                    SELECT b.category FROM agent_bad_case b JOIN agent_feedback f ON f.id=b.feedback_id WHERE f.task_id=?
                    """, String.class, taskId)).isEqualTo("FEEDBACK_INTENT");
            System.out.printf("M10 FEEDBACK case=%s category=FEEDBACK_INTENT replay=200%n", put.getBody().path("badCaseId").asText());
        }
        System.out.printf("M10 TRACE classifier=%s case=B15 intent=%s traceId=%s nodeSpan=%s%n", classifier, intent, traceId, nodeId);
    }

    private List<JsonNode> spansFor(Path file, String trace) throws IOException {
        var spans = new java.util.ArrayList<JsonNode>();
        try (var lines = Files.lines(file)) {
            for (String line : lines.filter(text -> text.contains(trace)).toList()) {
                var span = json.readTree(line);
                if (trace.equals(span.path("traceId").asText())) {
                    spans.add(span);
                }
            }
        }
        return spans;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M10_IT", matches = "1")
    void providerUsageTravelsWithTheIntentEvent() throws Exception {
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("finish_reason", "stop",
                                "message", Map.of("content", "{\"intent\":\"UNKNOWN\"}"))),
                        "usage", Map.of("prompt_tokens", 120, "completion_tokens", 30, "total_tokens", 150)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        mock.start();
        Path log = work.resolve("m10-metered.log");
        Path spans = Path.of("..", "python-agent", ".benchmark", "m10-metered", "python.spans.jsonl")
                .toAbsolutePath().normalize();
        try {
            var worker = startWorkflowWorker("m6", log, "http://127.0.0.1:" + port, Map.of(
                    "SERVICEPILOT_LLM_BASE_URL", "http://127.0.0.1:" + mock.getAddress().getPort() + "/v1/",
                    "SERVICEPILOT_LLM_MODEL", "metered-demo", "SERVICEPILOT_LLM_API_KEY", "mock-token",
                    "SERVICEPILOT_PYTHON_TRACE_FILE", spans.toString()));
            try {
                String token = customer("7001", "7301");
                String meteredTrace = UUID.randomUUID().toString().replace("-", "");
                var request = headers(token);
                request.set("traceparent", "00-" + meteredTrace + "-00f067aa0ba902b7-01");
                request.set("Idempotency-Key", randomKey());
                var accepted = http.postForEntity("/api/v1/agent/tasks",
                        new HttpEntity<>(Map.of("message", "模型计量模拟"), request), JsonNode.class);
                assertThat(accepted.getStatusCode().value()).isEqualTo(202);
                String task = accepted.getBody().path("taskId").asText();
                waitUntil(() -> "SUCCEEDED".equals(taskView(task, token).path("status").asText()));
                var usage = jdbc.queryForObject("""
                        SELECT token_usage FROM agent_event WHERE task_id=? AND event_type='INTENT_IDENTIFIED'
                        AND model_name='metered-demo'
                        """, String.class, task);
                assertThat(json.readTree(usage).path("totalTokens").asInt()).isEqualTo(150);
                assertThat(spansFor(spans, meteredTrace)).anyMatch(row -> row.path("name").asText().equals("llm.classify")
                        && row.at("/attributes/gen_ai.usage.input_tokens").asInt() == 120
                        && row.at("/attributes/gen_ai.usage.output_tokens").asInt() == 30);
                System.out.printf("M10 USAGE mock provider input=120 output=30 persisted=150 traceId=%s%n", meteredTrace);
            } finally {
                stopWorker(worker);
                System.out.print(Files.readString(log));
            }
        } finally {
            mock.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M8_IT", matches = "1")
    void lostTicketReceiptReusesTheOriginalWriteAndPreservesJavaFacts(int lostResponses) throws Exception {
        String customer = customer("7001", "7301");
        var log = work.resolve("lost-ticket.log");
        try (var proxy = new LostReceiptProxy(port, "/internal/v1/repair-tickets", lostResponses)) {
            var worker = startWorkflowWorker("m6", log, proxy.origin());
            try {
                String task = startM6(customer, "维修 SP2025120901 订单项4201 设备6102，故障：无法开机");
                String draft = waitForKind(task, customer, "REPAIR_CONFIRMATION").at("/data/confirmationId").asText();
                assertThat(write("/api/v1/repair-confirmations/" + draft + "/decision", customer, null, randomKey(),
                        Map.of("draftVersion", 1, "decision", "CONFIRMED")).getStatusCode().value()).isEqualTo(202);
                String expected = lostResponses == 1 ? "SUCCEEDED" : "NEEDS_REVIEW";
                waitUntil(() -> {
                    var view = taskView(task, customer);
                    assertThat(view.path("status").asText()).as(view.toString()).isNotEqualTo("FAILED");
                    return expected.equals(view.path("status").asText());
                });
                var done = taskView(task, customer);
                var ticket = done.at("/result/refs/ticketNo").asText();
                assertThat(ticket).startsWith("REP-");
                assertThat(ticketCount(draft)).isEqualTo(1);
                assertThat(done.path("reviewRequired").asBoolean()).isEqualTo(lostResponses == 3);
                if (lostResponses == 3) {
                    assertThat(done.path("reasonCode").asText()).isEqualTo("WRITE_OUTCOME_UNCONFIRMED");
                }
                assertThat(proxy.keys).hasSize(lostResponses == 1 ? 2 : 3).containsOnly("ticket-" + draft);
                assertThat(proxy.statuses).containsOnly(201);
                assertThat(proxy.requestBodies).containsOnly(proxy.requestBodies.getFirst());
                assertThat(Files.readString(log)).doesNotContain("Authorization", "按电源键", "无法开机");
                System.out.printf("M8 LOST_RECEIPT attempts=%s status=%s committedTickets=1%n", proxy.keys.size(), expected);
            } finally {
                stopWorker(worker);
                System.out.print(Files.readString(log));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_AGENT_IT_PYTHON", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M8_IT", matches = "1")
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M7_IT", matches = "1")
    void refundReceiptLostAfterCommitLeavesAnApplicationThatCanStillBeApproved() throws Exception {
        String customer = customer("7001", "7301");
        String number = "SP-" + randomKey().replace("-", "").substring(0, 29).toUpperCase(java.util.Locale.ROOT);
        jdbc.update("""
                INSERT INTO orders (order_no,customer_id,status,placed_at,updated_at)
                VALUES (?,7001,'SIGNED',UTC_TIMESTAMP(6) - INTERVAL 2 DAY,UTC_TIMESTAMP(6))
                """, number);
        jdbc.update("""
                INSERT INTO order_item (order_id,line_no,product_id,product_name_snapshot,model_snapshot,
                    quantity,status,delivered_at,updated_at)
                SELECT id,1,81,'M8 demo laptop','DEMO-14',2,'SIGNED',UTC_TIMESTAMP(6) - INTERVAL 1 DAY,UTC_TIMESTAMP(6)
                FROM orders WHERE order_no=?
                """, number);
        var log = work.resolve("lost-refund.log");
        try (var proxy = new LostReceiptProxy(port, "/internal/v1/refund-applications", 3)) {
            var worker = startWorkflowWorker("m7", log, proxy.origin());
            try {
                String task = startM6(customer, "退款 " + number);
                giveRefundReason(task, customer);
                waitUntil(() -> "NEEDS_REVIEW".equals(taskView(task, customer).path("status").asText()));
                var view = taskView(task, customer);
                var app = view.at("/result/refs/applicationId").asText();
                assertThat(view.at("/result/refs/refundStatus").asText()).isEqualTo("PENDING_APPROVAL");
                assertThat(proxy.keys).hasSize(3).containsOnly("refund-" + task);
                assertThat(proxy.statuses).containsOnly(201);
                assertThat(proxy.requestBodies).containsOnly(proxy.requestBodies.getFirst());
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_application WHERE task_id=?", Integer.class, task))
                        .isEqualTo(1);
                assertThat(write("/api/v1/refund-applications/" + app + "/decisions", supervisor("7401", "refund:approve"),
                        null, randomKey(), Map.of("decision", "APPROVED", "reason", "模拟复核通过")).getStatusCode().value()).isEqualTo(201);
                assertThat(taskView(task, customer).at("/result/refs/refundStatus").asText()).isEqualTo("APPROVED");
                System.out.println("M8 LOST_REFUND attempts=3 status=NEEDS_REVIEW committedApplications=1 approval=APPROVED");
            } finally {
                stopWorker(worker);
                System.out.print(Files.readString(log));
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M8_IT", matches = "1")
    void exhaustedOutboxLeavesAVisibleReviewWithoutInventingAResult() throws Exception {
        String task = randomKey();
        String outbox = randomKey();
        tasks.insertTask(task, TRACE, java.math.BigInteger.valueOf(7001), java.math.BigInteger.valueOf(7301),
                WORKER, "模拟派发失败");
        jdbc.update("""
                INSERT INTO agent_outbox (id,task_id,routing_key,traceparent,payload_json,attempt_count,next_attempt_at,created_at)
                VALUES (?,?,'agent.task.start.v1',?,'{}',5,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, outbox, task, TRACEPARENT);
        waitUntil(() -> "NEEDS_REVIEW".equals(tasks.findTask(task).status()));
        var view = taskView(task, customer("7001", "7301"));
        assertThat(view.path("reasonCode").asText()).isEqualTo("COMMAND_DELIVERY_UNCONFIRMED");
        assertThat(view.path("reviewRequired").asBoolean()).isTrue();
        assertThat(view.at("/result/refs").isMissingNode()).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_outbox WHERE id=?", String.class, outbox)).isEqualTo("DEAD");
        assertThat(tasks.findTask(task).lastEventSeq()).isZero();
        System.out.println("M8 OUTBOX exhausted -> NEEDS_REVIEW; original command kept as DEAD");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SERVICEPILOT_M8_IT", matches = "1")
    void aMissingEventSequenceIsRetriedAndDeadLetteredByRabbitMq() throws Exception {
        String task = startM6(customer("7001", "7301"), "模拟序号缺口");
        waitUntil(() -> tasks.dispatched(task) == 1);
        var sample = sampleEvent(task, 4, "COMPLETED", Map.of("outcome", "NO_ACTION", "message", "请提供一个明确的订单号",
                "flags", List.of(), "refs", Map.of("reasonCode", "ORDER_NUMBER_REQUIRED")));
        var factory = new ConnectionFactory();
        factory.setUri(System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        var payload = json.readTree(sample.payload());
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish("servicepilot.agent.v1", "agent.task.event.v1", true,
                    new AMQP.BasicProperties.Builder().deliveryMode(2).messageId(sample.id()).correlationId(task)
                            .type("agent.task.event.v1").build(),
                    json.writeValueAsBytes(Map.of("schemaVersion", 1, "messageId", sample.id(), "type", "agent.task.event.v1",
                            "traceId", TRACE, "traceparent", "00-" + TRACE + "-" + sample.spanId() + "-01",
                            "taskId", task, "occurredAt", "2026-12-15T06:00:00Z", "payload", payload)));
            channel.waitForConfirmsOrDie(5000);
            long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
            boolean delivered = false;
            while (!delivered && System.nanoTime() < deadline) {
                var dead = channel.basicGet("servicepilot.agent.events.v1.dead", false);
                if (dead == null) {
                    Thread.sleep(100);
                } else if (sample.id().equals(dead.getProps().getMessageId())) {
                    assertThat(dead.getProps().getHeaders().get("x-first-death-reason").toString()).isEqualTo("delivery_limit");
                    channel.basicAck(dead.getEnvelope().getDeliveryTag(), false);
                    delivered = true;
                }
            }
            assertThat(delivered).as("Gapped event reached the dead-letter queue").isTrue();
        }
        assertThat(tasks.findTask(task).lastEventSeq()).isZero();
        System.out.println("M8 EVENT_GAP lastSeq=0; RabbitMQ dead-letter reason=delivery_limit");
    }

    private Process startWorkflowWorker(String mode, Path log) throws IOException {
        return startWorkflowWorker(mode, log, "http://127.0.0.1:" + port);
    }

    private Process startWorkflowWorker(String mode, Path log, String javaOrigin) throws IOException {
        return startWorkflowWorker(mode, log, javaOrigin, Map.of());
    }

    private Process startWorkflowWorker(String mode, Path log, String javaOrigin, Map<String, String> settings) throws IOException {
        var launch = new ProcessBuilder(System.getenv("SERVICEPILOT_AGENT_IT_PYTHON"), "-m", "app.agent_worker")
                .directory(Path.of("..", "python-agent").toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        launch.environment().put("SERVICEPILOT_JAVA_BASE_URL", javaOrigin);
        launch.environment().put("SERVICEPILOT_AMQP_URL", System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        launch.environment().put("SERVICEPILOT_AGENT_SERVICE_TOKEN", worker(WORKER, M6_SCOPE));
        launch.environment().put("SERVICEPILOT_WORKER_JOURNAL", work.resolve("journal.sqlite").toString());
        launch.environment().put("SERVICEPILOT_AGENT_WORKFLOW", mode);
        launch.environment().put("SERVICEPILOT_REFUND_CHECKPOINT", work.resolve("refund.sqlite").toString());
        launch.environment().put("HF_HUB_OFFLINE", "1");
        for (String setting : java.util.List.of("BASE_URL", "MODEL", "API_KEY")) {
            launch.environment().remove("SERVICEPILOT_LLM_" + setting);
        }
        launch.environment().putAll(settings);
        return launch.start();
    }

    private static final class LostReceiptProxy implements AutoCloseable {
        final List<String> keys = new CopyOnWriteArrayList<>();
        final List<String> requestBodies = new CopyOnWriteArrayList<>();
        final List<Integer> statuses = new CopyOnWriteArrayList<>();
        private final HttpServer server;
        private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

        LostReceiptProxy(int javaPort, String writePath, int lostResponses) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + javaPort + exchange.getRequestURI()))
                            .timeout(Duration.ofSeconds(4))
                            .method(exchange.getRequestMethod(), body.length == 0
                                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
                    for (String name : List.of("Authorization", "X-Task-Id", "traceparent", "Idempotency-Key", "Content-Type")) {
                        String value = exchange.getRequestHeaders().getFirst(name);
                        if (value != null) {
                            request.header(name, value);
                        }
                    }
                    var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    if ("POST".equals(exchange.getRequestMethod())
                            && writePath.equals(exchange.getRequestURI().getPath())) {
                        keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                        requestBodies.add(new String(body, StandardCharsets.UTF_8));
                        statuses.add(response.statusCode());
                        if (keys.size() <= lostResponses) {
                            return;
                        }
                    }
                    for (String name : List.of("Content-Type", "X-Trace-Id")) {
                        response.headers().firstValue(name).ifPresent(value -> exchange.getResponseHeaders().set(name, value));
                    }
                    exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                    exchange.getResponseBody().write(response.body());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            client.close();
        }
    }

    private static void stopWorker(Process python) throws Exception {
        var workers = python.descendants().toList();
        workers.forEach(ProcessHandle::destroy);
        python.destroy();
        if (!python.waitFor(5, TimeUnit.SECONDS)) {
            python.destroyForcibly();
            python.waitFor(5, TimeUnit.SECONDS);
        }
        for (var worker : workers) {
            if (worker.isAlive()) {
                worker.destroyForcibly();
                worker.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    private String startM6(String token, String message) {
        var response = submit(token, UUID.randomUUID().toString(), message);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        return response.getBody().path("taskId").asText();
    }

    private JsonNode waitForKind(String task, String token, String kind) throws InterruptedException {
        waitUntil(() -> {
            var view = taskView(task, token);
            assertThat(view.path("status").asText()).as(view.toString()).isNotIn("FAILED", "SUCCEEDED");
            return view.at("/wait/kind").asText().equals(kind);
        });
        return taskView(task, token).path("wait");
    }

    private JsonNode succeeded(String task, String token) throws InterruptedException {
        waitUntil(() -> {
            var view = taskView(task, token);
            assertThat(view.path("status").asText()).as(view.toString()).isNotEqualTo("FAILED");
            return view.path("status").asText().equals("SUCCEEDED");
        });
        var view = taskView(task, token);
        assertThat(view.path("traceId").asText()).isEqualTo(TRACE);
        return view;
    }

    private JsonNode taskView(String task, String token) {
        var response = get("/api/v1/agent/tasks/" + task, token, null);
        assertThat(response.getStatusCode().value()).as(response.toString()).isEqualTo(200);
        return response.getBody();
    }

    private ResponseEntity<JsonNode> supply(String task, String token, JsonNode wait, Map<String, ?> input) {
        return write("/api/v1/agent/tasks/" + task + "/inputs", token, null, UUID.randomUUID().toString(),
                Map.of("waitId", wait.path("waitId").asText(), "input", input));
    }

    private ResponseEntity<JsonNode> write(String path, String token, String task, String key, Map<String, ?> data) {
        var headers = headers(token);
        if (task != null) {
            headers.set("X-Task-Id", task);
        }
        headers.set("Idempotency-Key", key);
        return http.postForEntity(path, new HttpEntity<>(data, headers), JsonNode.class);
    }

    private int ticketCount(String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM after_sales_ticket WHERE confirmation_id=?", Integer.class, id);
    }

    @FunctionalInterface
    private interface CheckedScenario {
        void run() throws Exception;
    }

    private void redeliverCommand(String taskId) throws Exception {
        var command = jdbc.queryForObject("SELECT id,traceparent,created_at FROM agent_outbox WHERE task_id=?",
                (rows, n) -> Map.of("schemaVersion", 1, "messageId", rows.getString("id"), "type", "agent.task.start.v1",
                        "taskId", taskId, "traceId", TRACE, "traceparent", rows.getString("traceparent"),
                        "occurredAt", rows.getObject("created_at", java.time.LocalDateTime.class).toInstant(ZoneOffset.UTC).toString(),
                        "payload", Map.of()), taskId);
        var factory = new ConnectionFactory();
        factory.setUri(System.getenv("SERVICEPILOT_AGENT_IT_AMQP"));
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            channel.confirmSelect();
            channel.basicPublish("servicepilot.agent.v1", "agent.task.start.v1", true,
                    new AMQP.BasicProperties.Builder().deliveryMode(2).contentType("application/json")
                            .messageId(command.get("messageId").toString()).correlationId(taskId).type("agent.task.start.v1").build(),
                    json.writeValueAsBytes(command));
            channel.waitForConfirmsOrDie(5000);
        }
    }

    private AgentEvent sampleEvent(String task, long sequence, String kind, Map<String, Object> data) throws Exception {
        String id = UUID.randomUUID().toString();
        var body = json.createObjectNode();
        body.put("schemaVersion", 1).put("messageId", id).put("taskId", task).put("type", "agent.task.event.v1")
                .put("traceId", TRACE).put("traceparent", TRACEPARENT).put("occurredAt", "2026-12-15T06:00:00Z");
        var payload = body.putObject("payload");
        payload.put("eventSeq", sequence).put("eventType", kind).put("nodeName", "test_node").put("durationMs", 0)
                .put("status", "OK").putNull("parentSpanId").putNull("modelName").putNull("tokenUsage").putNull("errorCode");
        payload.set("data", json.valueToTree(data));
        return AgentEvent.parse(json, json.writeValueAsBytes(body), id);
    }

    private static long linesContaining(Path file, String value) {
        try (var lines = Files.lines(file)) {
            return lines.filter(line -> line.contains(value)).count();
        } catch (IOException unavailable) {
            return 0;
        }
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Timed out waiting for the M4 workflow");
            }
            Thread.sleep(50);
        }
    }

    private ResponseEntity<JsonNode> submit(String token, String key, String message) {
        var headers = headers(token);
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/v1/agent/tasks", new HttpEntity<>(Map.of("message", message), headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, String token, String task) {
        var headers = headers(token);
        if (task != null) {
            headers.set("X-Task-Id", task);
        }
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private static HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.set("traceparent", TRACEPARENT);
        return headers;
    }

    private static String customer(String subject, String actor) {
        return CUSTOMERS.issue("servicepilot-customer", subject, Map.of("user_id", actor));
    }

    private static String worker(String subject, String scope) {
        return WORKERS.issue("servicepilot-agent-worker", subject, Map.of("scope", scope));
    }

    @Test
    void concurrentIdenticalTaskSubmissionsShareOneReceiptAndOneStart() throws Exception {
        var owner = customer("7001", "7301");
        var key = UUID.randomUUID().toString();
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<ResponseEntity<JsonNode>> submitOnce = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return submit(owner, key, "主板无法开机，申请维修");
            };
            var first = pool.submit(submitOnce);
            var second = pool.submit(submitOnce);
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertThat(a.getStatusCode().value()).isEqualTo(202);
            assertThat(b.getStatusCode().value()).isEqualTo(202);
            assertThat(a.getBody()).isEqualTo(b.getBody());
            assertThat(java.util.stream.Stream.of(a,b)
                    .filter(r -> "true".equals(r.getHeaders().getFirst("Idempotency-Replayed"))).count()).isOne();
            String task = a.getBody().path("taskId").asText();
            waitUntil(() -> tasks.dispatched(task) == 1);
            assertThat(submit(owner, key, "更换为退款").getStatusCode().value()).isEqualTo(409);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void repeatedGapAndLateDuplicateNeverAdvanceProjectionTwice() throws Exception {
        var task = submit(customer("7001","7301"), UUID.randomUUID().toString(), "键盘退款")
                .getBody().path("taskId").asText();
        waitUntil(() -> tasks.dispatched(task) == 1);
        var start = sampleEvent(task, 1, "STARTED", Map.of());
        var intent = sampleEvent(task, 2, "INTENT_IDENTIFIED", Map.of("intent","REFUND"));
        for (int i=0; i<2; i++) {
            assertThat(events.receive(intent)).isEqualTo(AgentEventService.Disposition.RETRY);
            assertThat(tasks.findTask(task).lastEventSeq()).isZero();
        }
        assertThat(events.receive(start)).isEqualTo(AgentEventService.Disposition.APPLIED);
        assertThat(events.receive(intent)).isEqualTo(AgentEventService.Disposition.APPLIED);
        assertThat(events.receive(start)).isEqualTo(AgentEventService.Disposition.DUPLICATE);
        assertThat(tasks.findTask(task).lastEventSeq()).isEqualTo(2);
        assertThat(tasks.findTask(task).intent()).isEqualTo("REFUND");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE task_id=?", Integer.class, task)).isEqualTo(2);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="SERVICEPILOT_M10_IT", matches="1")
    void feedbackCannotBeSubmittedAcrossCustomerBoundary() {
        var task = submit(customer("7001","7301"), UUID.randomUUID().toString(), "显示器售后")
                .getBody().path("taskId").asText();
        var response = http.exchange("/api/v1/agent/tasks/" + task + "/feedback", HttpMethod.PUT,
                new HttpEntity<>(Map.of("rating", 1, "category", "INTENT"), headers(customer("7002","7302"))), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody().path("code").asText()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Autowired RefundMapper policyMapper;

    @Test
    @EnabledIfEnvironmentVariable(named="SERVICEPILOT_M7_IT", matches="1")
    @org.springframework.transaction.annotation.Transactional
    void refundPolicySwitchUsesExclusiveEndAndInclusiveStart() {
        jdbc.update("""
                INSERT INTO refund_policy (id,product_id,policy_code,version,window_days,effective_from,effective_to,source_ref,created_at)
                VALUES (8761,82,'QA-SWITCH',1,7,'2025-01-01','2026-01-01','mock-policy/refund/v1',UTC_TIMESTAMP(6)),
                       (8762,82,'QA-SWITCH',2,7,'2026-01-01',NULL,'mock-policy/refund/v1',UTC_TIMESTAMP(6))
                """);
        var day = java.time.LocalDate.of(2026,1,1);
        var product = java.math.BigInteger.valueOf(82);
        assertThat(policyMapper.activePolicies(product, day.minusDays(1))).extracting(RefundMapper.Policy::version).containsExactly(1L);
        assertThat(policyMapper.activePolicies(product, day)).extracting(RefundMapper.Policy::version).containsExactly(2L);
    }

}
