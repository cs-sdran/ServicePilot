package com.servicepilot.warranty;

import java.time.Instant;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.servicepilot.warranty.WarrantyCalculator.ReasonCode.SIGNATURE_DATE_MISSING;
import static com.servicepilot.warranty.WarrantyCalculator.ReasonCode.SIGNATURE_NOT_EFFECTIVE;
import static com.servicepilot.warranty.WarrantyCalculator.ReasonCode.WARRANTY_RULE_UNAVAILABLE;
import static com.servicepilot.warranty.WarrantyCalculator.Status.IN_WARRANTY;
import static com.servicepilot.warranty.WarrantyCalculator.Status.UNDETERMINED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WarrantyCalculatorTest {

    private static final Instant DELIVERED_AT = Instant.parse("2025-12-09T02:00:00Z");
    private static final LocalDate SIGNED_ON = LocalDate.of(2025, 12, 9);
    private static final LocalDate EXPIRES_ON = LocalDate.of(2026, 12, 9);

    private final WarrantyCalculator calculator = new WarrantyCalculator();

    @ParameterizedTest
    @CsvSource({
            "2026-12-08, IN_WARRANTY",
            "2026-12-09, IN_WARRANTY",
            "2026-12-10, OUT_OF_WARRANTY"
    })
    void evaluatesWarrantyAroundExpiry(LocalDate evaluatedOn, WarrantyCalculator.Status expectedStatus) {
        var result = calculator.evaluate(DELIVERED_AT, 12, evaluatedOn);

        assertEquals(expectedStatus, result.status());
        assertEquals(SIGNED_ON, result.signedOn());
        assertEquals(EXPIRES_ON, result.expiresOn());
        assertEquals(evaluatedOn, result.evaluatedOn());
        assertNull(result.reasonCode());
    }

    @Test
    void reportsMissingSignatureDate() {
        var result = calculator.evaluate(null, 12, EXPIRES_ON);

        assertEquals(UNDETERMINED, result.status());
        assertEquals(SIGNATURE_DATE_MISSING, result.reasonCode());
        assertNull(result.signedOn());
        assertNull(result.expiresOn());
    }

    @Test
    void reportsSignatureNotYetEffective() {
        var result = calculator.evaluate(DELIVERED_AT, 12, SIGNED_ON.minusDays(1));

        assertEquals(UNDETERMINED, result.status());
        assertEquals(SIGNATURE_NOT_EFFECTIVE, result.reasonCode());
        assertEquals(SIGNED_ON, result.signedOn());
        assertNull(result.expiresOn());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = -1)
    void reportsUnavailablePolicy(Integer termMonths) {
        var result = calculator.evaluate(DELIVERED_AT, termMonths, EXPIRES_ON);

        assertEquals(UNDETERMINED, result.status());
        assertEquals(WARRANTY_RULE_UNAVAILABLE, result.reasonCode());
        assertEquals(SIGNED_ON, result.signedOn());
        assertNull(result.expiresOn());
    }

    @Test
    void usesShanghaiDateAndClampsToLastDayOfExpiryMonth() {
        Instant deliveredAt = Instant.parse("2026-01-30T16:00:00Z");
        LocalDate lastDayOfFebruary = LocalDate.of(2026, 2, 28);

        var result = calculator.evaluate(deliveredAt, 1, lastDayOfFebruary);

        assertEquals(IN_WARRANTY, result.status());
        assertEquals(LocalDate.of(2026, 1, 31), result.signedOn());
        assertEquals(lastDayOfFebruary, result.expiresOn());
    }

    @ParameterizedTest(name="{0} {1}")
    @org.junit.jupiter.params.provider.CsvFileSource(resources="/warranty-boundaries.csv", numLinesToSkip=1)
    void checksShanghaiPolicyCutover(String id, String category, Instant delivered, Integer months,
            LocalDate date, WarrantyCalculator.Status status, LocalDate expires, WarrantyCalculator.ReasonCode reason) {
        var actual = calculator.evaluate(delivered, months, date);
        assertEquals(status, actual.status());
        assertEquals(expires, actual.expiresOn());
        assertEquals(reason, actual.reasonCode());
        assertEquals(date, actual.evaluatedOn());
    }
}
