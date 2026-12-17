package com.servicepilot.warranty;

import java.math.BigInteger;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.servicepilot.warranty.WarrantyCalculator.ReasonCode.WARRANTY_RULE_UNAVAILABLE;
import static com.servicepilot.warranty.WarrantyCalculator.Status.IN_WARRANTY;
import static com.servicepilot.warranty.WarrantyCalculator.Status.UNDETERMINED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_WARRANTY_IT_URL", matches = "jdbc:mysql:.*")
class WarrantyQueryServiceTest {

    private static final String ORDER_NO = "SP2025120901";
    private static final BigInteger CUSTOMER_ID = BigInteger.valueOf(7001);
    private static final LocalDate EVALUATED_ON = LocalDate.of(2026, 12, 9);

    @Autowired
    private WarrantyQueryService service;

    @DynamicPropertySource
    static void mysqlUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_WARRANTY_IT_URL"));
    }

    @Test
    void evaluatesUsingTheBoundPolicyVersion() {
        BigInteger itemId = BigInteger.valueOf(4201);
        var result = service.findForCustomer(ORDER_NO, itemId, CUSTOMER_ID, EVALUATED_ON).orElseThrow();

        assertEquals(itemId, result.orderItemId());
        assertEquals(new WarrantyQueryService.Rule("W-DEMO14", 1, 12, "mock-policy/w-demo14/v1"), result.rule());
        assertEquals(LocalDate.of(2025, 12, 9), result.evaluation().signedOn());
        assertEquals(EVALUATED_ON, result.evaluation().expiresOn());
        assertEquals(IN_WARRANTY, result.evaluation().status());
    }

    @Test
    void interpretsDatabaseTimeAsUtcBeforeChoosingTheShanghaiDate() {
        var result = service.findForCustomer("SP2025121001", BigInteger.valueOf(4203), CUSTOMER_ID, EVALUATED_ON)
                .orElseThrow();

        assertEquals(LocalDate.of(2025, 12, 10), result.evaluation().signedOn());
        assertEquals(LocalDate.of(2026, 12, 10), result.evaluation().expiresOn());
    }

    @Test
    void returnsUndeterminedForAnExistingItemWithoutAPolicy() {
        var result = service.findForCustomer(ORDER_NO, BigInteger.valueOf(4202), CUSTOMER_ID, EVALUATED_ON)
                .orElseThrow();

        assertNull(result.rule());
        assertEquals(UNDETERMINED, result.evaluation().status());
        assertEquals(WARRANTY_RULE_UNAVAILABLE, result.evaluation().reasonCode());
    }

    @Test
    void returnsEmptyWhenTheOrderOrCustomerDoesNotMatch() {
        BigInteger itemId = BigInteger.valueOf(4201);
        assertTrue(service.findForCustomer("SP2025121001", itemId, CUSTOMER_ID, EVALUATED_ON).isEmpty());
        assertTrue(service.findForCustomer(ORDER_NO, itemId, BigInteger.valueOf(7002), EVALUATED_ON).isEmpty());
    }
}
