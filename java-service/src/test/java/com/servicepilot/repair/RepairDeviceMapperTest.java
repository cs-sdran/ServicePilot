package com.servicepilot.repair;

import java.math.BigInteger;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("mysql")
@EnabledIfEnvironmentVariable(named = "SERVICEPILOT_REPAIR_IT_URL", matches = "jdbc:mysql:.*")
class RepairDeviceMapperTest {

    private static final String ORDER_NO = "SP2025120901";
    private static final BigInteger ORDER_ITEM_ID = BigInteger.valueOf(4201);
    private static final BigInteger CUSTOMER_ID = BigInteger.valueOf(7001);

    @Autowired
    private RepairDeviceMapper mapper;

    @DynamicPropertySource
    static void mysqlUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("SERVICEPILOT_REPAIR_IT_URL"));
    }

    @ParameterizedTest
    @CsvSource({"6101, SP-DEMO-014-A", "6102, SP-DEMO-014-B"})
    void findsTheRequestedUnitOfTheSameOrderItem(long deviceId, String serialNumber) {
        var result = mapper.findForCustomer(ORDER_NO, ORDER_ITEM_ID, BigInteger.valueOf(deviceId), CUSTOMER_ID)
                .orElseThrow();

        assertThat(result).isEqualTo(new RepairDeviceMapper.Device(
                BigInteger.valueOf(deviceId), ORDER_ITEM_ID, serialNumber, "ServicePilot 模拟笔记本", "DEMO-14", "SIGNED"));
    }

    @ParameterizedTest
    @CsvSource({
            "SP2025120901, 4201, 6103, 7001",
            "SP2025121001, 4201, 6102, 7001",
            "SP2025120901, 4201, 6102, 7002",
            "SP2025120901, 4201, 9999, 7001"
    })
    void returnsEmptyWhenTheDeviceOrOrderScopeDoesNotMatch(String orderNo, long orderItemId, long deviceId, long customerId) {
        assertThat(mapper.findForCustomer(orderNo, BigInteger.valueOf(orderItemId), BigInteger.valueOf(deviceId),
                BigInteger.valueOf(customerId))).isEmpty();
    }
}
