package com.servicepilot.support;

import java.math.BigInteger;
import java.util.Optional;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SupportOperatorMapper {

    String ACTIVE_SUPPORT_SQL = """
            SELECT id FROM sys_user
            WHERE id = #{actorUserId} AND role_code = 'SUPPORT' AND status = 'ACTIVE'
            """;

    @Select(ACTIVE_SUPPORT_SQL + " FOR UPDATE")
    Optional<BigInteger> lockActiveSupport(@Param("actorUserId") BigInteger actorUserId);

    @Select(ACTIVE_SUPPORT_SQL)
    Optional<BigInteger> findActiveSupport(@Param("actorUserId") BigInteger actorUserId);
}
