package com.servicepilot.repair;

import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@Transactional
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_TICKET_SCHEMA_IT_URL", matches = "jdbc:mysql:.*")
class RepairTicketSchemaTest {

    private static final String INSERT_TICKET = """
            INSERT INTO after_sales_ticket (ticket_no, order_item_id, device_instance_id, fault_summary, created_at, updated_at)
            VALUES (?, ?, ?, '按电源键无响应', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """;
    private static final String TICKET_NO = "REP-SCHEMA-TEST";
    private static final long ORDER_ITEM_ID = 4201L;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void mysqlUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_TICKET_SCHEMA_IT_URL"));
    }

    @Test
    void acceptsTheMatchingPairAndDefaultsToOpen() {
        assertThat(jdbc.update(INSERT_TICKET, TICKET_NO, ORDER_ITEM_ID, 6102L)).isEqualTo(1);

        var stored = jdbc.queryForMap("""
                SELECT order_item_id, device_instance_id, status FROM after_sales_ticket WHERE ticket_no = ?
                """, TICKET_NO);
        assertThat(stored.get("order_item_id").toString()).isEqualTo("4201");
        assertThat(stored.get("device_instance_id").toString()).isEqualTo("6102");
        assertThat(stored.get("status")).isEqualTo("OPEN");
    }

    @ParameterizedTest
    @ValueSource(longs = {6103, 9999})
    void rejectsADeviceOutsideTheOrderItem(long deviceId) {
        SQLException failure = sqlFailure(() -> jdbc.update(INSERT_TICKET, TICKET_NO, ORDER_ITEM_ID, deviceId));
        assertThat(failure.getSQLState()).isEqualTo("23000");
        assertThat(failure.getErrorCode()).isIn(1216, 1452);
        if (failure.getErrorCode() == 1452) {
            assertThat(failure.getMessage()).contains("fk_after_sales_ticket_device_item");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM after_sales_ticket WHERE ticket_no = ?",
                Integer.class, TICKET_NO)).isZero();
    }

    @Test
    void referencesTheDeviceAndOrderItemAsOnePair() {
        var columns = jdbc.queryForList("""
                SELECT CONCAT(COLUMN_NAME, ':', REFERENCED_TABLE_NAME, ':', REFERENCED_COLUMN_NAME)
                FROM information_schema.KEY_COLUMN_USAGE
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'after_sales_ticket'
                  AND CONSTRAINT_NAME = 'fk_after_sales_ticket_device_item'
                ORDER BY ORDINAL_POSITION
                """, String.class);

        assertThat(columns).containsExactly("device_instance_id:device_instance:device_instance_id",
                "order_item_id:device_instance:order_item_id");
    }

    @Test
    void requiresADeviceId() {
        assertConstraint(1048, "device_instance_id",
                () -> jdbc.update(INSERT_TICKET, TICKET_NO, ORDER_ITEM_ID, null));
    }

    @Test
    void rejectsADuplicateTicketNumber() {
        jdbc.update(INSERT_TICKET, TICKET_NO, ORDER_ITEM_ID, 6101L);

        assertConstraint(1062, "uq_after_sales_ticket_no",
                () -> jdbc.update(INSERT_TICKET, TICKET_NO, ORDER_ITEM_ID, 6102L));
    }

    @Test
    void rejectsAnUnknownStatus() {
        assertConstraint(3819, "chk_after_sales_ticket_status", () -> jdbc.update("""
                INSERT INTO after_sales_ticket (ticket_no, order_item_id, device_instance_id, fault_summary,
                                                status, created_at, updated_at)
                VALUES (?, ?, ?, '按电源键无响应', 'INVALID_STATUS', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, TICKET_NO, ORDER_ITEM_ID, 6102L));
    }

    private static void assertConstraint(int errorCode, String fieldOrConstraint, Runnable write) {
        SQLException failure = sqlFailure(write);
        assertThat(failure.getErrorCode()).isEqualTo(errorCode);
        assertThat(failure.getMessage()).contains(fieldOrConstraint);
    }

    private static SQLException sqlFailure(Runnable write) {
        var failure = assertThrows(DataAccessException.class, write::run);
        return assertInstanceOf(SQLException.class, failure.getMostSpecificCause());
    }
}
