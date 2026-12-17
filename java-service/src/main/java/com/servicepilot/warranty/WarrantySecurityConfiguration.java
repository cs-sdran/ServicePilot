package com.servicepilot.warranty;

import java.io.IOException;
import java.time.Clock;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.BusinessTime;
import com.servicepilot.web.ApiBearerSecurity;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WarrantySecurityConfiguration {

    static final String CUSTOMER_AUDIENCE = "servicepilot-customer";

    @Bean
    @Order(1)
    @Profile("mysql & warranty-http")
    SecurityFilterChain warrantySecurity(HttpSecurity http, ObjectMapper json,
                                         @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, WarrantyController.PATH,
                "请提供有效的客户凭证", HttpMethod.GET);
    }

    @Bean
    SecurityFilterChain defaultSecurity(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(auth -> auth.requestMatchers("/api/**", "/internal/**")
                        .denyAll().anyRequest().permitAll())
                .build();
    }

    @Bean
    @Profile("mysql & (warranty-http | order-http | agent-http)")
    JwtDecoder customerJwtDecoder(@Value("${servicepilot.security.customer-public-key}") Resource publicKey,
                                  @Value("${servicepilot.security.customer-issuer}") String issuer) throws IOException {
        return ApiBearerSecurity.decoder(publicKey, issuer, CUSTOMER_AUDIENCE, List.of());
    }

    @Bean
    @Profile("mysql & warranty-http")
    Clock businessClock() {
        return Clock.system(BusinessTime.SHANGHAI);
    }
}
