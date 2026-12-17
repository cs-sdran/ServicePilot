package com.servicepilot.product;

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
@Profile("mysql & catalog-http")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class ProductCatalogSecurity {

    @Bean
    @Order(10)
    SecurityFilterChain supportProductCatalogSecurity(HttpSecurity http, ObjectMapper json,
                                                       @Qualifier("supportJwtDecoder") JwtDecoder decoder)
            throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, ProductCatalogController.PATH,
                "请提供有效的售后凭证", HttpMethod.GET);
    }

    @Bean
    @Order(13)
    SecurityFilterChain supportAvailableProductsSecurity(HttpSecurity http, ObjectMapper json,
                                                        @Qualifier("supportJwtDecoder") JwtDecoder decoder)
            throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, ProductCatalogController.AVAILABLE_PATH,
                "请提供有效的售后凭证", HttpMethod.GET);
    }
}
