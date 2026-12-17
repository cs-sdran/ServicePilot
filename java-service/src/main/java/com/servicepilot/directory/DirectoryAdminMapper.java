package com.servicepilot.directory;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface DirectoryAdminMapper {

    @Select("SELECT CAST(id AS CHAR) AS customer_id, customer_no, display_name, status FROM customer WHERE customer_no = #{number}")
    @ConstructorArgs({
            @Arg(column = "customer_id", javaType = String.class),
            @Arg(column = "customer_no", javaType = String.class),
            @Arg(column = "display_name", javaType = String.class),
            @Arg(column = "status", javaType = String.class)
    })
    Optional<CustomerEntry> findCustomer(@Param("number") String number);

    @Insert("""
            INSERT INTO customer (customer_no, display_name, status, created_at, updated_at)
            VALUES (#{number}, #{name}, 'ACTIVE', #{now}, #{now})
            """)
    void insertCustomer(@Param("number") String number, @Param("name") String name, @Param("now") LocalDateTime now);

    String EMPLOYEE_QUERY = """
            SELECT CAST(id AS CHAR) AS user_id, username, role_code, status FROM sys_user
            WHERE role_code IN ('SUPPORT', 'SUPERVISOR')
            """;

    @Select(EMPLOYEE_QUERY + " AND username = #{username}")
    @Results(id = "employeeEntry")
    @ConstructorArgs({
            @Arg(column = "user_id", javaType = String.class),
            @Arg(column = "username", javaType = String.class),
            @Arg(column = "role_code", javaType = String.class),
            @Arg(column = "status", javaType = String.class)
    })
    Optional<EmployeeEntry> findEmployee(@Param("username") String username);

    @Select(EMPLOYEE_QUERY + " AND id = #{userId} FOR UPDATE")
    @ResultMap("employeeEntry")
    Optional<EmployeeEntry> lockEmployee(@Param("userId") BigInteger userId);

    @Insert("""
            INSERT INTO sys_user (username, password_hash, role_code, status, created_at, updated_at)
            VALUES (#{username}, '!external-login-only', #{role}, 'ACTIVE', #{now}, #{now})
            """)
    void insertEmployee(@Param("username") String username, @Param("role") String role, @Param("now") LocalDateTime now);

    @Update("UPDATE sys_user SET status = #{status}, updated_at = #{now} WHERE id = #{userId}")
    void updateEmployeeStatus(@Param("userId") BigInteger userId, @Param("status") String status,
                              @Param("now") LocalDateTime now);

    record CustomerEntry(String customerId, String customerNo, String displayName, String status) {}

    record EmployeeEntry(String userId, String username, String roleCode, String status) {}
}
