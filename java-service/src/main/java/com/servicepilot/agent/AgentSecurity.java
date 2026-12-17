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
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("mysql & agent-http")
class AgentSecurity {
    @Bean
    JwtDecoder agentWorkerJwtDecoder(@Value("${servicepilot.security.worker-public-key}") Resource key,
                                     @Value("${servicepilot.security.worker-issuer}") String issuer) throws IOException {
        return ApiBearerSecurity.decoder(key, issuer, "servicepilot-agent-worker",
                subject -> subject != null && subject.matches("[A-Za-z0-9._-]{1,64}"), List.of());
    }

    @Bean @Order(30)
    SecurityFilterChain taskCollectionSecurity(HttpSecurity http, ObjectMapper json,
                                           @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.TASKS, "请提供有效的客户凭证",
                HttpMethod.GET, HttpMethod.POST);
    }

    @Bean @Order(31)
    SecurityFilterChain taskReadSecurity(HttpSecurity http, ObjectMapper json,
                                         @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.TASK, "请提供有效的客户凭证", HttpMethod.GET);
    }

    @Bean @Order(32)
    SecurityFilterChain contextSecurity(HttpSecurity http, ObjectMapper json,
                                        @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.CONTEXT, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(33)
    SecurityFilterChain agentOrderSecurity(HttpSecurity http, ObjectMapper json,
                                           @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.ORDER, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(34)
    SecurityFilterChain agentWarrantySecurity(HttpSecurity http, ObjectMapper json,
                                              @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.WARRANTY, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(35)
    SecurityFilterChain customerInputsSecurity(HttpSecurity http, ObjectMapper json,
                                               @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.INPUTS, "请提供有效的客户凭证", HttpMethod.POST);
    }

    @Bean @Order(36)
    SecurityFilterChain agentInputSecurity(HttpSecurity http, ObjectMapper json,
                                            @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.INPUT, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(37)
    SecurityFilterChain draftSecurity(HttpSecurity http, ObjectMapper json,
                                      @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.DRAFT, "请提供有效的服务凭证", HttpMethod.POST);
    }

    @Bean @Order(38)
    SecurityFilterChain decisionSecurity(HttpSecurity http, ObjectMapper json,
                                         @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.DECISION, "请提供有效的客户凭证", HttpMethod.POST);
    }

    @Bean @Order(39)
    SecurityFilterChain agentTicketCreateSecurity(HttpSecurity http, ObjectMapper json,
                                                 @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.TICKETS, "请提供有效的服务凭证", HttpMethod.POST);
    }

    @Bean @Order(40)
    SecurityFilterChain agentTicketVerifySecurity(HttpSecurity http, ObjectMapper json,
                                                 @Qualifier("agentWorkerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.TICKET, "请提供有效的服务凭证", HttpMethod.GET);
    }

    @Bean @Order(46) @Profile("agent-feedback")
    SecurityFilterChain customerFeedbackSecurity(HttpSecurity http, ObjectMapper json,
                                                 @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentFeedbackController.FEEDBACK,
                "请提供有效的客户凭证", HttpMethod.PUT);
    }

    @Bean @Order(47)
    SecurityFilterChain taskEventsSecurity(HttpSecurity http, ObjectMapper json,
                                           @Qualifier("customerJwtDecoder") JwtDecoder decoder) throws Exception {
        return ApiBearerSecurity.protect(http, json, decoder, AgentTaskController.EVENTS,
                "请提供有效的客户凭证", HttpMethod.GET);
    }
}
