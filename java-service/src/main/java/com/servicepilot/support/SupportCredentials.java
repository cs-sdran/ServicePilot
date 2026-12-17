package com.servicepilot.support;

import java.io.IOException;
import java.util.List;

import com.servicepilot.web.ApiBearerSecurity;
import com.servicepilot.web.BusinessResourceId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;

@Configuration(proxyBeanMethods = false)
@Profile("mysql & (repair-http | order-write-http | catalog-http | catalog-write-http | customer-profile-http | directory-admin-http)")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SupportCredentials {

    public static final String AUDIENCE = "servicepilot-support";
    public static final String CUSTOMER_ID_CLAIM = "customer_id";

    @Bean
    JwtDecoder supportJwtDecoder(@Value("${servicepilot.security.support-public-key}") Resource publicKey,
                                 @Value("${servicepilot.security.support-issuer}") String issuer) throws IOException {
        var customerScope = new JwtClaimValidator<Object>(CUSTOMER_ID_CLAIM,
                value -> value instanceof String id && BusinessResourceId.parse(id).isPresent());
        return ApiBearerSecurity.decoder(publicKey, issuer, AUDIENCE, List.of(customerScope));
    }
}
