package com.servicepilot.directory;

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
@Profile("mysql & directory-admin-http")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class DirectoryAdminSecurity {

    @Bean
    @Order(17)
    SecurityFilterChain customerDirectorySecurity(HttpSecurity http, ObjectMapper json,
                                                  @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, DirectoryAdminController.CUSTOMERS,
                "请提供有效的售后凭证", HttpMethod.GET, HttpMethod.POST);
    }

    @Bean
    @Order(18)
    SecurityFilterChain employeeDirectorySecurity(HttpSecurity http, ObjectMapper json,
                                                  @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, DirectoryAdminController.USERS,
                "请提供有效的售后凭证", HttpMethod.GET, HttpMethod.POST);
    }

    @Bean
    @Order(19)
    SecurityFilterChain employeeStatusSecurity(HttpSecurity http, ObjectMapper json,
                                               @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, DirectoryAdminController.USER_STATUS,
                "请提供有效的售后凭证", HttpMethod.PATCH);
    }
}
