package com.servicepilot.agent;

import java.io.IOException;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.web.ApiBearerSecurity;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("mysql & agent-http & refund-http")
class RefundSecurity {
    @Bean
    JwtDecoder refundSupervisorJwtDecoder(@Value("${servicepilot.security.supervisor-public-key}") Resource key,
                                          @Value("${servicepilot.security.supervisor-issuer}") String issuer) throws IOException {
        return ApiBearerSecurity.decoder(key, issuer, RefundService.SUPERVISOR_AUDIENCE, List.of());
    }

    @Bean @Order(41)
    SecurityFilterChain refundSubmit(HttpSecurity http, ObjectMapper json,
                                     @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RefundController.INTERNAL, "请提供有效的服务凭证", HttpMethod.POST);
    }

    @Bean @Order(42)
    SecurityFilterChain refundVerify(HttpSecurity http, ObjectMapper json,
                                     @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RefundController.INTERNAL_ITEM, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(43)
    SecurityFilterChain refundDecision(HttpSecurity http, ObjectMapper json,
                                       @Qualifier("refundSupervisorJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RefundController.DECISIONS, "请提供有效的主管凭证", HttpMethod.POST);
    }

    @Bean @Order(44)
    SecurityFilterChain refundQueue(HttpSecurity http, ObjectMapper json,
                                    @Qualifier("refundSupervisorJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RefundController.PUBLIC, "请提供有效的主管凭证", HttpMethod.GET);
    }

    @Bean @Order(45)
    SecurityFilterChain refundDetail(HttpSecurity http, ObjectMapper json,
                                     @Qualifier("customerJwtDecoder") JwtDecoder customer,
                                     @Qualifier("refundSupervisorJwtDecoder") JwtDecoder supervisor) throws Exception {
        JwtDecoder either = token -> {
            try {
                var jwt = customer.decode(token);
                if (jwt.getAudience().contains(RefundService.SUPERVISOR_AUDIENCE)) {
                    throw new JwtException("Invalid customer audience");
                }
                return jwt;
            } catch (JwtException invalidCustomer) {
                return supervisor.decode(token);
            }
        };
        return ApiBearerSecurity.protect(http, json, either, RefundController.PUBLIC_ITEM, "请提供有效的凭证", HttpMethod.GET);
    }
}
