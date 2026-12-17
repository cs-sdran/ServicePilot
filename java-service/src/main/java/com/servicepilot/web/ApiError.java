package com.servicepilot.web;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

public record ApiError(String code, String message, boolean retryable, String traceId, Map<String, Object> details) {

    public static ApiError from(HttpServletRequest request, String code, String message, boolean retryable) {
        return from(request, code, message, retryable, Map.of());
    }

    public static ApiError from(HttpServletRequest request, String code, String message, boolean retryable,
                                Map<String, Object> details) {
        return new ApiError(code, message, retryable, ApiTraceFilter.traceId(request), details);
    }
}
