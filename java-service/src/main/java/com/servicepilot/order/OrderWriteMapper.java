package com.servicepilot.order;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface OrderWriteMapper {

    @Select("SELECT status FROM customer WHERE id = #{customerId} FOR SHARE")
    Optional<String> lockCustomerStatus(@Param("customerId") BigInteger customerId);

    @Select("""
            <script>
            SELECT id, name, model, status
            FROM product
            WHERE id IN
            <foreach collection="productIds" item="id" open="(" separator="," close=")">
                #{id}
            </foreach>
            ORDER BY id
            FOR SHARE
            </script>
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "name", javaType = String.class),
            @Arg(column = "model", javaType = String.class),
            @Arg(column = "status", javaType = String.class)
    })
    List<Product> lockProducts(@Param("productIds") List<BigInteger> productIds);

    @Insert("""
            INSERT INTO orders (order_no, customer_id, status, placed_at, updated_at)
            VALUES (#{orderNo}, #{customerId}, 'PLACED', #{now}, #{now})
            """)
    void insertOrder(@Param("orderNo") String orderNo, @Param("customerId") BigInteger customerId,
                     @Param("now") LocalDateTime now);

    @Select("SELECT id FROM orders WHERE order_no = #{orderNo}")
    BigInteger findOrderId(@Param("orderNo") String orderNo);

    @Insert("""
            INSERT INTO order_item (order_id, line_no, product_id, product_name_snapshot, model_snapshot,
                                    quantity, status, updated_at)
            VALUES (#{orderId}, #{lineNo}, #{product.id}, #{product.name}, #{product.model},
                    #{quantity}, 'PENDING_SIGNATURE', #{now})
            """)
    void insertItem(@Param("orderId") BigInteger orderId, @Param("lineNo") int lineNo,
                    @Param("product") Product product, @Param("quantity") int quantity, @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, order_no, status, placed_at
            FROM orders
            WHERE order_no = #{orderNo} AND customer_id = #{customerId}
            FOR UPDATE
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "order_no", javaType = String.class),
            @Arg(column = "status", javaType = String.class),
            @Arg(column = "placed_at", javaType = LocalDateTime.class)
    })
    Optional<LockedOrder> lockOrder(@Param("orderNo") String orderNo, @Param("customerId") BigInteger customerId);

    @Select("""
            SELECT product_id, status, quantity
            FROM order_item WHERE order_id = #{orderId} AND id = #{itemId}
            FOR UPDATE
            """)
    @ConstructorArgs({
            @Arg(column = "product_id", javaType = BigInteger.class),
            @Arg(column = "status", javaType = String.class),
            @Arg(column = "quantity", javaType = int.class)
    })
    Optional<LockedItem> lockItem(@Param("orderId") BigInteger orderId, @Param("itemId") BigInteger itemId);

    @Select("""
            SELECT id FROM warranty_policy WHERE product_id = #{productId}
                AND effective_from <= #{signedOn} AND (effective_to IS NULL OR effective_to > #{signedOn})
            ORDER BY effective_from, id LIMIT 2 FOR SHARE
            """)
    List<BigInteger> findApplicablePolicies(@Param("productId") BigInteger productId, @Param("signedOn") LocalDate signedOn);

    @Update("""
            UPDATE order_item SET status = 'SIGNED', delivered_at = #{deliveredAtUtc},
                   warranty_policy_id = #{policyId,jdbcType=BIGINT}, updated_at = #{now}
            WHERE id = #{itemId} AND status = 'PENDING_SIGNATURE'
            """)
    int recordReceipt(@Param("itemId") BigInteger itemId, @Param("deliveredAtUtc") LocalDateTime deliveredAtUtc,
                      @Param("policyId") BigInteger policyId, @Param("now") LocalDateTime now);

    @Select("SELECT COUNT(*) FROM order_item WHERE order_id = #{orderId} AND status = 'PENDING_SIGNATURE'")
    int countPendingItems(@Param("orderId") BigInteger orderId);

    @Update("UPDATE orders SET status = #{status}, updated_at = #{now} WHERE id = #{orderId}")
    void updateOrderStatus(@Param("orderId") BigInteger orderId, @Param("status") String status,
                           @Param("now") LocalDateTime now);

    @Select("SELECT COUNT(*) FROM device_instance WHERE order_item_id = #{itemId}")
    int countRegisteredDevices(@Param("itemId") BigInteger itemId);

    @Insert("""
            INSERT INTO device_instance (order_item_id, serial_number, created_at)
            VALUES (#{itemId}, #{serialNumber}, #{now})
            """)
    void insertDevice(@Param("itemId") BigInteger itemId, @Param("serialNumber") String serialNumber,
                      @Param("now") LocalDateTime now);

    @Select("SELECT device_instance_id FROM device_instance WHERE serial_number = #{serialNumber}")
    BigInteger findDeviceId(@Param("serialNumber") String serialNumber);

    record Product(BigInteger id, String name, String model, String status) {}

    record LockedOrder(BigInteger id, String orderNo, String status, LocalDateTime placedAtUtc) {}

    record LockedItem(BigInteger productId, String status, int quantity) {}
}
