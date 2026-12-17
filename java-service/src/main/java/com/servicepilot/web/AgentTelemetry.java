package com.servicepilot.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentTelemetry {
    private static final Logger LOG = LoggerFactory.getLogger(AgentTelemetry.class);
    private static final W3CTraceContextPropagator PROPAGATOR = W3CTraceContextPropagator.getInstance();
    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override public Iterable<String> keys(Map<String, String> values) { return values.keySet(); }
        @Override public String get(Map<String, String> values, String key) { return values.get(key); }
    };
    private static final Tracer TRACER = createTracer();

    private AgentTelemetry() {}

    public static SpanScope span(String name, SpanKind kind, String parent) {
        var context = parent == null ? Context.root() : PROPAGATOR.extract(Context.root(), Map.of("traceparent", parent), GETTER);
        var span = TRACER.spanBuilder(name).setSpanKind(kind).setParent(context).startSpan();
        return new SpanScope(span, span.makeCurrent());
    }

    public static String currentTraceparent() {
        var carrier = new HashMap<String, String>();
        PROPAGATOR.inject(Context.current(), carrier, Map::put);
        return carrier.get("traceparent");
    }

    private static Tracer createTracer() {
        String file = System.getProperty("servicepilot.trace.file", System.getenv("SERVICEPILOT_JAVA_TRACE_FILE"));
        var builder = SdkTracerProvider.builder();
        if (file != null && !file.isBlank()) {
            builder.addSpanProcessor(SimpleSpanProcessor.create(new JsonlExporter(Path.of(file))));
        }
        return builder.build().get("servicepilot.java");
    }

    public record SpanScope(Span span, Scope scope) implements AutoCloseable {
        @Override
        public void close() {
            scope.close();
            span.end();
        }
    }

    private static final class JsonlExporter implements SpanExporter {
        private final Path file;
        private final ObjectMapper json = new ObjectMapper();
        private final AtomicBoolean warned = new AtomicBoolean();

        private JsonlExporter(Path file) {
            this.file = file.toAbsolutePath();
        }

        @Override
        public synchronized CompletableResultCode export(Collection<SpanData> spans) {
            try {
                Files.createDirectories(file.getParent());
                var output = new StringBuilder();
                for (var span : spans) {
                    var fields = new LinkedHashMap<String, Object>();
                    fields.put("service", "java-service");
                    fields.put("name", span.getName());
                    fields.put("traceId", span.getTraceId());
                    fields.put("spanId", span.getSpanId());
                    fields.put("parentSpanId", span.getParentSpanContext().isValid() ? span.getParentSpanId() : null);
                    fields.put("startUnixNanos", span.getStartEpochNanos());
                    fields.put("durationMs", (span.getEndEpochNanos() - span.getStartEpochNanos()) / 1_000_000.0);
                    fields.put("status", span.getStatus().getStatusCode().name());
                    var attributes = new LinkedHashMap<String, Object>();
                    span.getAttributes().forEach((key, value) -> attributes.put(key.getKey(), value));
                    fields.put("attributes", attributes);
                    output.append(json.writeValueAsString(fields)).append('\n');
                }
                Files.writeString(file, output, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return CompletableResultCode.ofSuccess();
            } catch (IOException | RuntimeException failure) {
                if (warned.compareAndSet(false, true)) {
                    LOG.warn("Trace export unavailable ({})", failure.getClass().getSimpleName());
                }
                return CompletableResultCode.ofFailure();
            }
        }

        @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
        @Override public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
    }
}
