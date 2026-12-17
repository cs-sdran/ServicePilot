package com.servicepilot.warranty;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WarrantyOrderItemMapper {

    @Select("""
            SELECT item.id AS order_item_id,
                   item.delivered_at AS delivered_at_utc,
                   policy.policy_code,
                   policy.version AS policy_version,
                   policy.term_months,
                   policy.source_ref
            FROM orders AS o
            JOIN order_item AS item ON item.order_id = o.id
            LEFT JOIN warranty_policy AS policy
                ON policy.id = item.warranty_policy_id AND policy.product_id = item.product_id
            WHERE o.order_no = #{orderNo}
              AND item.id = #{orderItemId}
              AND o.customer_id = #{authorizedCustomerId}
            """)
    @ConstructorArgs({
            @Arg(column = "order_item_id", javaType = BigInteger.class),
            @Arg(column = "delivered_at_utc", javaType = LocalDateTime.class),
            @Arg(column = "policy_code", javaType = String.class),
            @Arg(column = "policy_version", javaType = Long.class),
            @Arg(column = "term_months", javaType = Integer.class),
            @Arg(column = "source_ref", javaType = String.class)
    })
    Optional<Inputs> findForCustomer(
            @Param("orderNo") String orderNo,
            @Param("orderItemId") BigInteger orderItemId,
            @Param("authorizedCustomerId") BigInteger authorizedCustomerId
    );

    record Inputs(
            BigInteger orderItemId,
            LocalDateTime deliveredAtUtc,
            String policyCode,
            Long policyVersion,
            Integer termMonths,
            String sourceRef
    ) {}
}
