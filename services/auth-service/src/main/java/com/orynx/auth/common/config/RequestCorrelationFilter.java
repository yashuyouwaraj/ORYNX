package com.orynx.auth.common.config;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestCorrelationFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_MDC_KEY = "requestId";
    public static final String CORRELATION_ID_MDC_KEY = "correlationId";
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:/-]{1,128}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String requestId = sanitize(request.getHeader("X-Request-ID"));
        String correlationId = sanitize(request.getHeader("X-Correlation-ID"));
        if (correlationId == null) {
            correlationId = requestId;
        }

        if (requestId != null) {
            MDC.put(REQUEST_ID_MDC_KEY, requestId);
        }
        Span currentSpan = Span.current();
        boolean validSpan = currentSpan != null && currentSpan.getSpanContext().isValid();
        if (correlationId != null) {
            MDC.put(CORRELATION_ID_MDC_KEY, correlationId);
            if (validSpan) {
                currentSpan.setAttribute("orynx.correlation.id", correlationId);
            }
        }
        String traceId = validSpan ? currentSpan.getSpanContext().getTraceId() : null;
        String spanId = validSpan ? currentSpan.getSpanContext().getSpanId() : null;
        if (traceId == null || spanId == null) {
            String tp = request.getHeader("traceparent");
            if (tp != null && tp.trim().matches("^([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$")) {
                String[] parts = tp.trim().split("-");
                if (!"ff".equalsIgnoreCase(parts[0])
                        && !"00000000000000000000000000000000".equals(parts[1])
                        && !"0000000000000000".equals(parts[2])) {
                    traceId = parts[1].toLowerCase(java.util.Locale.ROOT);
                    spanId = parts[2].toLowerCase(java.util.Locale.ROOT);
                }
            }
        }
        boolean setTraceMdc = false;
        boolean setSpanMdc = false;
        if (traceId != null && MDC.get("trace_id") == null) {
            MDC.put("trace_id", traceId);
            setTraceMdc = true;
        }
        if (spanId != null && MDC.get("span_id") == null) {
            MDC.put("span_id", spanId);
            setSpanMdc = true;
        }
        if (traceId != null) {
            response.setHeader("X-Trace-Id", traceId);
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(REQUEST_ID_MDC_KEY);
            MDC.remove(CORRELATION_ID_MDC_KEY);
            if (setTraceMdc) {
                MDC.remove("trace_id");
            }
            if (setSpanMdc) {
                MDC.remove("span_id");
            }
        }
    }

    static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return SAFE_ID_PATTERN.matcher(trimmed).matches() ? trimmed : null;
    }
}
