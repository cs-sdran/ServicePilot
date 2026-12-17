package com.servicepilot.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

public final class TestJwtIssuer {

    private final String issuer;
    private final RSAPublicKey publicKey;
    private final NimbusJwtEncoder encoder;

    public TestJwtIssuer(String issuer) {
        this.issuer = issuer;
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            var keys = generator.generateKeyPair();
            publicKey = (RSAPublicKey) keys.getPublic();
            var key = new RSAKey.Builder(publicKey).privateKey(keys.getPrivate()).build();
            encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public String publicKeyLocation() throws IOException {
        var pem = Files.createTempFile("servicepilot-test-public-", ".pem");
        pem.toFile().deleteOnExit();
        String encoded = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(publicKey.getEncoded());
        Files.writeString(pem, "-----BEGIN PUBLIC KEY-----\n" + encoded + "\n-----END PUBLIC KEY-----\n");
        return pem.toUri().toString();
    }

    public String issue(String audience, String subject, Map<String, Object> additionalClaims) {
        return issueAs(issuer, audience, subject, Instant.now().plusSeconds(600), additionalClaims);
    }

    public String issueAs(String issuerClaim, String audience, String subject, Instant expiresAt,
                          Map<String, Object> additionalClaims) {
        var claims = JwtClaimsSet.builder().issuer(issuerClaim).audience(List.of(audience)).subject(subject);
        if (expiresAt != null) {
            claims.expiresAt(expiresAt);
        }
        additionalClaims.forEach(claims::claim);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims.build()))
                .getTokenValue();
    }
}
