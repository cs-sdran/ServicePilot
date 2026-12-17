package com.servicepilot.order;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface OrderQueryMapper {

    @Select("""
            <script>
            SELECT id, order_no, status, placed_at FROM orders
            WHERE customer_id = #{authorizedCustomerId}
            <if test="beforeTime != null">
                AND (placed_at &lt; #{beforeTime} OR (placed_at = #{beforeTime} AND id &lt; #{beforeId}))
            </if>
            ORDER BY placed_at DESC, id DESC
            LIMIT #{rowLimit}
            </script>
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "order_no", javaType = String.class),
            @Arg(column = "status", javaType = String.class),
            @Arg(column = "placed_at", javaType = LocalDateTime.class)
    })
    List<SummaryRow> listForCustomer(@Param("authorizedCustomerId") BigInteger authorizedCustomerId,
                                     @Param("beforeTime") LocalDateTime beforeTime,
                                     @Param("beforeId") BigInteger beforeId, @Param("rowLimit") int rowLimit);

    @Select("""
            SELECT o.order_no, o.status AS order_status, item.id AS order_item_id, item.product_id,
                   item.product_name_snapshot, item.model_snapshot, item.quantity, item.status AS item_status,
                   item.delivered_at, device.device_instance_id, device.serial_number
            FROM orders AS o
            LEFT JOIN order_item AS item ON item.order_id = o.id
            LEFT JOIN device_instance AS device ON device.order_item_id = item.id
            WHERE o.order_no = #{orderNo} AND o.customer_id = #{authorizedCustomerId}
            ORDER BY item.line_no, device.device_instance_id
            """)
    @ConstructorArgs({
            @Arg(column = "order_no", javaType = String.class),
            @Arg(column = "order_status", javaType = String.class),
            @Arg(column = "order_item_id", javaType = BigInteger.class),
            @Arg(column = "product_id", javaType = BigInteger.class),
            @Arg(column = "product_name_snapshot", javaType = String.class),
            @Arg(column = "model_snapshot", javaType = String.class),
            @Arg(column = "quantity", javaType = Integer.class),
            @Arg(column = "item_status", javaType = String.class),
            @Arg(column = "delivered_at", javaType = LocalDateTime.class),
            @Arg(column = "device_instance_id", javaType = BigInteger.class),
            @Arg(column = "serial_number", javaType = String.class)
    })
    List<Row> findForCustomer(@Param("orderNo") String orderNo,
                              @Param("authorizedCustomerId") BigInteger authorizedCustomerId);

    record SummaryRow(BigInteger orderId, String orderNo, String status, LocalDateTime placedAtUtc) {}

    record Row(String orderNo, String orderStatus, BigInteger orderItemId, BigInteger productId, String productName,
               String model, Integer quantity, String itemStatus, LocalDateTime deliveredAtUtc,
               BigInteger deviceInstanceId, String serialNumber) {}
}
