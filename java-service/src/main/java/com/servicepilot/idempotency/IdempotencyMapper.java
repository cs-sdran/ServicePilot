package com.servicepilot.idempotency;

import java.time.LocalDateTime;
import java.util.Optional;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface IdempotencyMapper {

    @Select("""
            SELECT request_digest, response_json FROM idempotency_record
            WHERE scope_key = #{scope} AND operation = #{operation} AND idempotency_key = #{key}
            FOR UPDATE
            """)
    @ConstructorArgs({
            @Arg(column = "request_digest", javaType = byte[].class),
            @Arg(column = "response_json", javaType = String.class)
    })
    Optional<Replay> findReplay(@Param("scope") String scope, @Param("operation") String operation,
                                @Param("key") String key);

    @Insert("""
            INSERT INTO idempotency_record (scope_key, operation, idempotency_key, request_digest, response_status,
                                            response_json, created_at)
            VALUES (#{scope}, #{operation}, #{key}, #{digest}, #{responseStatus}, #{responseJson}, #{createdAt})
            """)
    void saveReplay(@Param("scope") String scope, @Param("operation") String operation, @Param("key") String key,
                    @Param("digest") byte[] digest, @Param("responseStatus") int responseStatus,
                    @Param("responseJson") String responseJson, @Param("createdAt") LocalDateTime createdAt);

    record Replay(byte[] requestDigest, String responseJson) {}
}
