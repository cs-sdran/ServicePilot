package com.servicepilot.repair;

import java.math.BigInteger;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface RepairDeviceMapper {

    String DEVICE_FOR_CUSTOMER_SQL = """
            SELECT device.device_instance_id,
                   device.order_item_id,
                   device.serial_number,
                   item.product_name_snapshot,
                   item.model_snapshot,
                   item.status AS order_item_status
            FROM orders AS o
            JOIN order_item AS item ON item.order_id = o.id
            JOIN device_instance AS device ON device.order_item_id = item.id
            WHERE o.order_no = #{orderNo}
              AND item.id = #{orderItemId}
              AND device.device_instance_id = #{deviceInstanceId}
              AND o.customer_id = #{authorizedCustomerId}
            """;

    @Select(DEVICE_FOR_CUSTOMER_SQL)
    @Results(id = "repairDevice")
    @ConstructorArgs({
            @Arg(column = "device_instance_id", javaType = BigInteger.class),
            @Arg(column = "order_item_id", javaType = BigInteger.class),
            @Arg(column = "serial_number", javaType = String.class),
            @Arg(column = "product_name_snapshot", javaType = String.class),
            @Arg(column = "model_snapshot", javaType = String.class),
            @Arg(column = "order_item_status", javaType = String.class)
    })
    Optional<Device> findForCustomer(
            @Param("orderNo") String orderNo,
            @Param("orderItemId") BigInteger orderItemId,
            @Param("deviceInstanceId") BigInteger deviceInstanceId,
            @Param("authorizedCustomerId") BigInteger authorizedCustomerId
    );

    @Select(DEVICE_FOR_CUSTOMER_SQL + " FOR SHARE")
    @ResultMap("repairDevice")
    Optional<Device> findForCustomerForShare(
            @Param("orderNo") String orderNo,
            @Param("orderItemId") BigInteger orderItemId,
            @Param("deviceInstanceId") BigInteger deviceInstanceId,
            @Param("authorizedCustomerId") BigInteger authorizedCustomerId
    );

    record Device(
            BigInteger deviceInstanceId,
            BigInteger orderItemId,
            String serialNumber,
            String productName,
            String model,
            String orderItemStatus
    ) {}
}
