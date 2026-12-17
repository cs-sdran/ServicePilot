package com.servicepilot.web;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

public final class ApiBearerSecurity {

    private ApiBearerSecurity() {}

    public static SecurityFilterChain protect(HttpSecurity http, ObjectMapper json, JwtDecoder decoder,
                                               String path, String missingCredentialMessage, HttpMethod... methods)
            throws Exception {
        AuthenticationEntryPoint unauthenticated = (request, response, failure) -> {
            response.setStatus(401);
            response.setHeader("WWW-Authenticate", "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(),
                    ApiError.from(request, "UNAUTHENTICATED", missingCredentialMessage, false));
        };
        return http.securityMatcher(path)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> {
                    for (HttpMethod method : methods) {
                        auth.requestMatchers(method, path).authenticated();
                    }
                    auth.anyRequest().denyAll();
                })
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthenticated))
                .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.decoder(decoder))
                        .authenticationEntryPoint(unauthenticated))
                .addFilterBefore(new ApiTraceFilter(), BearerTokenAuthenticationFilter.class)
                .build();
    }

    public static JwtDecoder decoder(Resource publicKey, String issuer, String audience,
                                     List<OAuth2TokenValidator<Jwt>> endpointValidators) throws IOException {
        return decoder(publicKey, issuer, audience, subject -> BusinessResourceId.parse(subject).isPresent(),
                endpointValidators);
    }

    public static JwtDecoder decoder(Resource publicKey, String issuer, String audience, Predicate<String> subjectValidator,
                                     List<OAuth2TokenValidator<Jwt>> endpointValidators) throws IOException {
        var validators = new ArrayList<OAuth2TokenValidator<Jwt>>();
        validators.add(JwtValidators.createDefaultWithIssuer(issuer));
        validators.add(new JwtClaimValidator<Instant>(JwtClaimNames.EXP, Objects::nonNull));
        validators.add(new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                value -> value != null && value.contains(audience)));
        validators.add(new JwtClaimValidator<String>(JwtClaimNames.SUB, subjectValidator));
        validators.addAll(endpointValidators);

        try (var key = publicKey.getInputStream()) {
            var decoder = NimbusJwtDecoder.withPublicKey(RsaKeyConverters.x509().convert(key)).build();
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
            return decoder;
        }
    }
}
