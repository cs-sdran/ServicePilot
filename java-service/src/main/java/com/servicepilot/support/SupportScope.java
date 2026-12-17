package com.servicepilot.support;

import java.math.BigInteger;

import org.springframework.security.oauth2.jwt.Jwt;

public record SupportScope(BigInteger actorUserId, BigInteger customerId) {

    public static SupportScope from(Jwt support) {
        return new SupportScope(new BigInteger(support.getSubject()),
                new BigInteger(support.getClaimAsString(SupportCredentials.CUSTOMER_ID_CLAIM)));
    }
}
