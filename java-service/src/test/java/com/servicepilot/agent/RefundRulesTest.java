package com.servicepilot.agent;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RefundRulesTest {
    private static final Instant DELIVERED = Instant.parse("2026-12-02T02:00:00.123456Z");
    private static final Instant SEVEN_DAYS = Instant.parse("2026-12-09T02:00:00.123456Z");

    @Test
    void sevenCalendarDaysKeepTheShanghaiTimeOfDayAndIncludeTheDeadline() {
        assertThat(RefundService.eligibleUntil(DELIVERED, SEVEN_DAYS.minusNanos(1000), 7)).isEqualTo(SEVEN_DAYS);
        assertThat(RefundService.eligibleUntil(DELIVERED, SEVEN_DAYS, 7)).isEqualTo(SEVEN_DAYS);
        assertThatThrownBy(() -> RefundService.eligibleUntil(DELIVERED, SEVEN_DAYS.plusNanos(1000), 7))
                .isInstanceOfSatisfying(AgentTaskService.Rejected.class, error ->
                        assertThat(error.details).containsEntry("reasonCode", "REFUND_WINDOW_EXPIRED"));
    }

    @Test
    void deadlineUsesConfiguredDaysAndRejectsZero() {
        assertThat(RefundService.eligibleUntil(DELIVERED, DELIVERED, 3))
                .isEqualTo(Instant.parse("2026-12-05T02:00:00.123456Z"));
        assertThatThrownBy(() -> RefundService.eligibleUntil(DELIVERED, DELIVERED, 0))
                .isInstanceOfSatisfying(AgentTaskService.Rejected.class, error -> {
                    assertThat(error.code).isEqualTo("REFUND_POLICY_CONFIG_ERROR");
                    assertThat(error.details).containsEntry("reasonCode", "POLICY_INVALID");
                });
    }

    @ParameterizedTest
    @CsvSource({"CANCELLED,ITEM_CANCELLED", "PENDING_SIGNATURE,ITEM_NOT_SIGNED", "SIGNED,DELIVERY_TIME_MISSING"})
    void validatesOrderItemAndMissingSignature(String status, String reason) {
        var row = new RefundMapper.Item(BigInteger.ONE, BigInteger.TWO, 2, status, null);
        assertThatThrownBy(() -> RefundService.deliveredAt(row, DELIVERED))
                .isInstanceOfSatisfying(AgentTaskService.Rejected.class, error ->
                        assertThat(error.details).containsEntry("reasonCode", reason));
    }

    @Test
    void rejectsSignatureWhichHasNotTakenEffect() {
        var row = new RefundMapper.Item(BigInteger.ONE, BigInteger.TWO, 2, "SIGNED",
                LocalDateTime.ofInstant(DELIVERED.plusSeconds(1), ZoneOffset.UTC));
        assertThatThrownBy(() -> RefundService.deliveredAt(row, DELIVERED))
                .isInstanceOfSatisfying(AgentTaskService.Rejected.class, error ->
                        assertThat(error.details).containsEntry("reasonCode", "DELIVERY_NOT_EFFECTIVE"));
    }

    @ParameterizedTest(name="{0} {1}")
    @org.junit.jupiter.params.provider.CsvFileSource(resources="/refund-boundaries.csv", numLinesToSkip=1)
    void checksItemBeforeDeadline(String id, String category, String status, Instant delivered,
            Instant evaluated, int days, Instant deadline, String reason) {
        var item = new RefundMapper.Item(BigInteger.ONE, BigInteger.TWO, 2, status,
                delivered == null ? null : LocalDateTime.ofInstant(delivered, ZoneOffset.UTC));
        if (reason != null) {
            assertThatThrownBy(() -> RefundService.eligibleUntil(RefundService.deliveredAt(item, evaluated), evaluated, days))
                    .isInstanceOfSatisfying(AgentTaskService.Rejected.class,
                            error -> assertThat(error.details).containsEntry("reasonCode", reason));
        } else {
            assertThat(RefundService.eligibleUntil(RefundService.deliveredAt(item, evaluated), evaluated, days))
                    .isEqualTo(deadline);
        }
    }
}
