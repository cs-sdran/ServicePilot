package com.servicepilot.web;

import java.io.IOException;
import java.util.regex.Pattern;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

public final class ApiTraceFilter extends OncePerRequestFilter {

    private static final String TRACE_ATTRIBUTE = ApiTraceFilter.class.getName() + ".traceId";
    private static final Pattern TRACEPARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-[0-9a-f]{2}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try (var trace = AgentTelemetry.span("http.server", SpanKind.SERVER, validParent(request.getHeader("traceparent")))) {
            var span = trace.span();
            String traceId = span.getSpanContext().getTraceId();
            request.setAttribute(TRACE_ATTRIBUTE, traceId);
            response.setHeader("X-Trace-Id", traceId);
            span.setAttribute("http.request.method", request.getMethod());
            try {
                chain.doFilter(request, response);
            } catch (IOException | ServletException | RuntimeException error) {
                span.setStatus(StatusCode.ERROR);
                span.setAttribute("error.type", error.getClass().getSimpleName());
                throw error;
            } finally {
                int status = response.getStatus();
                span.setAttribute("http.response.status_code", status);
                if (status >= 500) {
                    span.setStatus(StatusCode.ERROR);
                }
                if (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern) {
                    span.setAttribute("http.route", pattern);
                }
            }
        }
    }

    public static String traceId(HttpServletRequest request) {
        return (String) request.getAttribute(TRACE_ATTRIBUTE);
    }

    private static String validParent(String traceparent) {
        if (traceparent != null && traceparent.length() == 55) {
            var fields = TRACEPARENT.matcher(traceparent);
            if (fields.matches() && !fields.group(1).equals("0".repeat(32)) && !fields.group(2).equals("0".repeat(16))) {
                return traceparent;
            }
        }
        return null;
    }
}
