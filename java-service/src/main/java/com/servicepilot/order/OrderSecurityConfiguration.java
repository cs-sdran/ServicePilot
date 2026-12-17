package com.servicepilot.order;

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
@Profile("mysql & (order-http | order-write-http)")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class OrderSecurityConfiguration {

    @Bean
    @Order(5)
    @Profile("order-http")
    SecurityFilterChain customerOrderSecurity(HttpSecurity http, ObjectMapper json,
                                              @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, CustomerOrderController.PATH,
                "请提供有效的客户凭证", HttpMethod.GET);
    }

    @Bean
    @Order(6)
    @Profile("order-http")
    SecurityFilterChain customerOrderListSecurity(HttpSecurity http, ObjectMapper json,
                                                  @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, CustomerOrderController.LIST_PATH,
                "请提供有效的客户凭证", HttpMethod.GET);
    }

    @Bean
    @Order(7)
    @Profile("order-write-http")
    SecurityFilterChain supportOrderWriteSecurity(HttpSecurity http, ObjectMapper json,
                                                   @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, SupportOrderController.PATH,
                "请提供有效的售后凭证", HttpMethod.POST);
    }

    @Bean
    @Order(8)
    @Profile("order-write-http")
    SecurityFilterChain supportOrderReceiptSecurity(HttpSecurity http, ObjectMapper json,
                                                     @Qualifier("supportJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, SupportOrderController.RECEIPT_PATH,
                "请提供有效的售后凭证", HttpMethod.POST);
    }

    @Bean
    @Order(9)
    @Profile("order-write-http")
    SecurityFilterChain supportDeviceRegistrationSecurity(HttpSecurity http, ObjectMapper json,
                                                          @Qualifier("supportJwtDecoder") JwtDecoder decoder)
            throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, SupportOrderController.DEVICE_PATH,
                "请提供有效的售后凭证", HttpMethod.POST);
    }
}
