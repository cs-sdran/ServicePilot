package com.servicepilot.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("mysql")
public class IdempotencyStore {

    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9._:-]{1,80}");

    private final IdempotencyMapper records;
    private final ObjectMapper json;

    IdempotencyStore(IdempotencyMapper records, ObjectMapper json) {
        this.records = records;
        this.json = json;
    }

    public static void requireKey(String key) {
        if (key == null || !KEY_FORMAT.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid Idempotency-Key");
        }
    }

    public static byte[] digest(ArrayNode fields) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(fields.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    public <T> Optional<T> findReplay(String scope, String operation, String key, byte[] digest, Class<T> snapshotType,
                                      Supplier<? extends RuntimeException> conflict) {
        return records.findReplay(scope, operation, key).map(replay -> {
            if (!MessageDigest.isEqual(digest, replay.requestDigest())) {
                throw conflict.get();
            }
            try {
                return json.readValue(replay.responseJson(), snapshotType);
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("Could not read the idempotency snapshot", failure);
            }
        });
    }

    public void save(String scope, String operation, String key, byte[] digest, int status, Object result,
                     LocalDateTime createdAtUtc) {
        try {
            records.saveReplay(scope, operation, key, digest, status, json.writeValueAsString(result), createdAtUtc);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Could not write the idempotency snapshot", failure);
        }
    }
}
