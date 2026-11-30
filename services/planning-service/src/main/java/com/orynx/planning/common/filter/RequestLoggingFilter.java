package com.orynx.planning.common.filter;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

@Slf4j
@Component
public class RequestLoggingFilter extends OncePerRequestFilter {
    public static final String REQUEST_ID_MDC_KEY = "requestId";
    public static final String CORRELATION_ID_MDC_KEY = "correlationId";
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:/-]{1,128}$");
    private static final Pattern TRACEPARENT_PATTERN = Pattern.compile(
            "^([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$"
    );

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
            if (tp != null) {
                var m = TRACEPARENT_PATTERN.matcher(tp.trim());
                if (m.matches() && !"ff".equalsIgnoreCase(m.group(1))
                        && !"00000000000000000000000000000000".equals(m.group(2))
                        && !"0000000000000000".equals(m.group(3))) {
                    traceId = m.group(2).toLowerCase(java.util.Locale.ROOT);
                    spanId = m.group(3).toLowerCase(java.util.Locale.ROOT);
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
            String uri = request.getRequestURI();
            if (uri == null || !uri.startsWith("/actuator/health")) {
                log.info(
                        "[{}] {} {}",
                        correlationId != null ? correlationId : "-",
                        request.getMethod(),
                        uri
                );
            }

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
