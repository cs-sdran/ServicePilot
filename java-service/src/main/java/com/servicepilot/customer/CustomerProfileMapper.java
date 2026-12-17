package com.servicepilot.customer;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface CustomerProfileMapper {

    String FIND_BY_ID = """
            SELECT id, customer_no, display_name, status
            FROM customer
            WHERE id = #{customerId}
            """;

    @Select(FIND_BY_ID)
    @Results(id = "customerProfileRow")
    @ConstructorArgs({
            @Arg(column = "id", javaType = BigInteger.class),
            @Arg(column = "customer_no", javaType = String.class),
            @Arg(column = "display_name", javaType = String.class),
            @Arg(column = "status", javaType = String.class)
    })
    Optional<Customer> findById(@Param("customerId") BigInteger customerId);

    @Select(FIND_BY_ID + " FOR UPDATE")
    @ResultMap("customerProfileRow")
    Optional<Customer> lockById(@Param("customerId") BigInteger customerId);

    @Update("UPDATE customer SET display_name = #{displayName}, updated_at = #{now} WHERE id = #{customerId}")
    void rename(@Param("customerId") BigInteger customerId, @Param("displayName") String displayName,
                @Param("now") LocalDateTime now);

    @Update("UPDATE customer SET status = #{status}, updated_at = #{now} WHERE id = #{customerId}")
    void updateStatus(@Param("customerId") BigInteger customerId, @Param("status") String status,
                      @Param("now") LocalDateTime now);

    record Customer(BigInteger id, String customerNo, String displayName, String status) {}
}
