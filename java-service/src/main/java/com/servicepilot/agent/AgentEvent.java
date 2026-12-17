package com.servicepilot.agent;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

record AgentEvent(String id, String taskId, long sequence, String traceId, String spanId, String parentId, String type,
                  String node, LocalDateTime occurredAt, long duration, String status, String model, String tokenUsage,
                  String errorCode, String payload, byte[] digest, JsonNode data, String traceparent) {
    private static final Pattern TRACE = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}");

    static AgentEvent parse(ObjectMapper json, byte[] body, String messageId) throws IOException {
        require(body.length <= 16_384);
        var envelope = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        require(envelope != null && envelope.isObject() && envelope.size() == 8
                && number(envelope, "schemaVersion") == 1 && text(envelope, "type").equals("agent.task.event.v1"));
        String id = AgentTaskService.uuid(text(envelope, "messageId"));
        require(id.equals(messageId));
        String taskId = AgentTaskService.uuid(text(envelope, "taskId"));
        String traceId = text(envelope, "traceId");
        String traceparent = text(envelope, "traceparent");
        var trace = TRACE.matcher(traceparent);
        require(trace.matches() && trace.group(1).equals(traceId)
                && !traceId.equals("0".repeat(32)) && !trace.group(2).equals("0".repeat(16)));
        String time = text(envelope, "occurredAt");
        require(time.endsWith("Z"));
        var occurredAt = LocalDateTime.ofInstant(Instant.parse(time), ZoneOffset.UTC);
        var payload = envelope.path("payload");
        require(payload.isObject() && payload.size() == 10 && payload.path("data").isObject());
        long sequence = number(payload, "eventSeq");
        long duration = number(payload, "durationMs");
        require(sequence > 0 && duration >= 0);
        String type = text(payload, "eventType");
        String status = text(payload, "status");
        String node = text(payload, "nodeName");
        String parent = nullableText(payload, "parentSpanId");
        String error = nullableText(payload, "errorCode");
        require(node.matches("[a-z][a-z0-9_]{0,63}") && (parent == null || parent.matches("[0-9a-f]{16}")));
        String model = nullableText(payload, "modelName");
        var usage = payload.path("tokenUsage");
        require(!usage.isMissingNode());
        if (model != null) {
            require(node.equals("identify_intent") && model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,63}"));
        }
        if (!usage.isNull()) {
            require(model != null && usage.isObject() && usage.size() == 3);
            long input = number(usage, "inputTokens");
            long output = number(usage, "outputTokens");
            require(input >= 0 && input <= 1_000_000_000L && output >= 0 && output <= 1_000_000_000L
                    && input + output == number(usage, "totalTokens"));
        }
        require((type.equals("FAILED") || type.equals("REVIEW_REQUIRED"))
                ? status.equals("ERROR") && error != null && error.matches("[A-Z][A-Z0-9_]{0,63}")
                : status.equals("OK") && error == null);
        byte[] canonical = json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsBytes(json.convertValue(envelope, Object.class));
        return new AgentEvent(id, taskId, sequence, traceId, trace.group(2), parent, type, node, occurredAt, duration,
                status, model, usage.isNull() ? null : usage.toString(), error, payload.toString(),
                digest(canonical), payload.path("data"), traceparent);
    }

    static String text(JsonNode node, String field) {
        require(node.path(field).isTextual());
        return node.path(field).textValue();
    }

    private static String nullableText(JsonNode node, String field) {
        return node.path(field).isNull() ? null : text(node, field);
    }

    private static long number(JsonNode node, String field) {
        var value = node.path(field);
        require(value.isIntegralNumber() && value.canConvertToLong());
        return value.longValue();
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid agent event");
        }
    }

    private static byte[] digest(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
