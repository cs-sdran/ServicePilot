package com.servicepilot.repair;

import java.math.BigInteger;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_TICKET_CREATION_IT_URL", matches = "jdbc:mysql:.*")
class RepairTicketServiceTest {

    private static final BigInteger SUPPORT = BigInteger.valueOf(7201);
    private static final BigInteger CUSTOMER = BigInteger.valueOf(7001);

    private final String key = "ticket-it-" + UUID.randomUUID();
    private final String fault = "建单测试 " + key;

    @Autowired
    private RepairTicketService service;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void mysqlUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_TICKET_CREATION_IT_URL"));
    }

    @AfterEach
    void removeThisTestsRows() {
        jdbc.update("""
                DELETE audit FROM ticket_action AS audit JOIN after_sales_ticket AS ticket ON audit.ticket_id = ticket.id
                WHERE ticket.fault_summary = ?
                """, fault);
        jdbc.update("DELETE FROM idempotency_record WHERE operation = ? AND idempotency_key = ?",
                RepairTicketService.OPERATION, key);
        jdbc.update("DELETE FROM after_sales_ticket WHERE fault_summary = ?", fault);
    }

    @Test
    void writesTheTicketAuditAndSnapshotAndReplaysTheOriginalTicket() {
        var created = service.createForSupport(SUPPORT, CUSTOMER, key, request(null));
        var replay = service.createForSupport(SUPPORT, CUSTOMER, key, request(" "));

        assertThat(created.replayed()).isFalse();
        assertThat(replay).isEqualTo(new RepairTicketService.Creation(created.ticket(), true));
        assertThat(created.ticket().status()).isEqualTo("OPEN");
        assertThat(created.ticket().deviceInstanceId()).isEqualTo("6102");
        assertCounts(1, 1, 1);

        var action = jdbc.queryForMap("""
                SELECT actor_user_id, action_code, from_status, to_status FROM ticket_action WHERE ticket_id = ?
                """, new BigInteger(created.ticket().ticketId()));
        assertThat(action.get("actor_user_id").toString()).isEqualTo("7201");
        assertThat(action).containsEntry("action_code", "CREATED").containsEntry("to_status", "OPEN")
                .containsEntry("from_status", null);
    }

    @Test
    void sameKeyWithChangedContentConflicts() {
        service.createForSupport(SUPPORT, CUSTOMER, key, request("检查适配器"));

        var failure = assertThrows(RepairTicketService.Rejected.class,
                () -> service.createForSupport(SUPPORT, CUSTOMER, key, request("建议送修")));
        assertThat(failure.reason()).isEqualTo(RepairTicketService.Reason.IDEMPOTENCY_CONFLICT);
        assertCounts(1, 1, 1);
    }

    @Test
    void concurrentRequestsWithTheSameKeyCreateOnlyOneTicket() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var one = pool.submit(() -> {
                start.await();
                return service.createForSupport(SUPPORT, CUSTOMER, key, request(null));
            });
            var two = pool.submit(() -> {
                start.await();
                return service.createForSupport(SUPPORT, CUSTOMER, key, request(null));
            });
            start.countDown();
            var first = one.get(12, TimeUnit.SECONDS);
            var second = two.get(12, TimeUnit.SECONDS);

            assertThat(second.ticket()).isEqualTo(first.ticket());
            assertThat(second.replayed()).isNotEqualTo(first.replayed());
            assertCounts(1, 1, 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rollsBackWhenTheDatabaseRejectsTheAuditWrite() {
        var failure = assertThrows(DataAccessException.class,
                () -> service.createForSupport(BigInteger.valueOf(7202), CUSTOMER, key, request(null)));

        assertThat(failure.getMostSpecificCause().getMessage()).contains("Fixture rejects the audit write after the ticket insert");
        assertCounts(0, 0, 0);
    }

    @Test
    void rejectsBothAnInactiveSupportUserAndACustomerUser() {
        for (long actor : new long[]{7203, 7204}) {
            var failure = assertThrows(RepairTicketService.Rejected.class,
                    () -> service.createForSupport(BigInteger.valueOf(actor), CUSTOMER, key, request(null)));
            assertThat(failure.reason()).isEqualTo(RepairTicketService.Reason.FORBIDDEN);
        }
        assertCounts(0, 0, 0);
    }

    @Test
    void rejectsADeviceOutsideTheAuthorizedCustomerOrItem() {
        var anotherCustomer = assertThrows(RepairTicketService.Rejected.class,
                () -> service.createForSupport(SUPPORT, BigInteger.valueOf(7002), key, request(null)));
        var anotherItem = assertThrows(RepairTicketService.Rejected.class,
                () -> service.createForSupport(SUPPORT, CUSTOMER, key,
                        new RepairTicketService.CreateRequest("SP2025120901", BigInteger.valueOf(4201),
                                BigInteger.valueOf(6103), fault, null)));

        assertThat(anotherCustomer.reason()).isEqualTo(RepairTicketService.Reason.RESOURCE_NOT_FOUND);
        assertThat(anotherItem.reason()).isEqualTo(RepairTicketService.Reason.RESOURCE_NOT_FOUND);
        assertCounts(0, 0, 0);
    }

    @Test
    void requiresASignedOrderItemForNewTickets() {
        var cancelled = new RepairTicketService.CreateRequest("SP2025121101", BigInteger.valueOf(4204),
                BigInteger.valueOf(6104), fault, null);
        var failure = assertThrows(RepairTicketService.Rejected.class,
                () -> service.createForSupport(SUPPORT, CUSTOMER, key, cancelled));

        assertThat(failure.reason()).isEqualTo(RepairTicketService.Reason.ORDER_ITEM_NOT_SERVICEABLE);
        assertCounts(0, 0, 0);
    }

    private RepairTicketService.CreateRequest request(String recommendation) {
        return new RepairTicketService.CreateRequest("SP2025120901", BigInteger.valueOf(4201),
                BigInteger.valueOf(6102), fault, recommendation);
    }

    private void assertCounts(int tickets, int actions, int snapshots) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM after_sales_ticket WHERE fault_summary = ?",
                Integer.class, fault)).isEqualTo(tickets);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ticket_action AS audit JOIN after_sales_ticket AS ticket ON audit.ticket_id = ticket.id
                WHERE ticket.fault_summary = ?
                """, Integer.class, fault)).isEqualTo(actions);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_record WHERE operation = ? AND idempotency_key = ?",
                Integer.class, RepairTicketService.OPERATION, key)).isEqualTo(snapshots);
    }
}
