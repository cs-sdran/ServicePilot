package com.servicepilot.repair;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicepilot.web.ApiBearerSecurity;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("mysql & repair-http")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class RepairTicketSecurityConfiguration {

    @Bean
    @Order(2)
    SecurityFilterChain repairTicketSecurity(HttpSecurity http, ObjectMapper json,
                                             @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RepairTicketController.PATH,
                "请提供有效的售后凭证", HttpMethod.GET, HttpMethod.POST);
    }

    @Bean
    @Order(3)
    SecurityFilterChain repairTicketDetailSecurity(HttpSecurity http, ObjectMapper json,
                                                   @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RepairTicketController.DETAIL_PATH,
                "请提供有效的售后凭证", HttpMethod.GET);
    }

    @Bean
    @Order(4)
    SecurityFilterChain repairTicketTransitionSecurity(HttpSecurity http, ObjectMapper json,
                                                       @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RepairTicketController.TRANSITION_PATH,
                "请提供有效的售后凭证", HttpMethod.POST);
    }

    @Bean
    @Order(20)
    SecurityFilterChain repairTicketArchiveSecurity(HttpSecurity http, ObjectMapper json,
                                                    @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, RepairTicketController.ARCHIVE_PATH,
                "请提供有效的售后凭证", HttpMethod.POST);
    }
}
