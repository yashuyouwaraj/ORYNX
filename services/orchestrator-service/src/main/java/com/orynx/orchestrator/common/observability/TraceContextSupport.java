package com.orynx.orchestrator.common.observability;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;

import java.util.Collections;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 41: W3C Trace Context (traceparent) parsing, validation, and MDC/Span resolution.
 * Ensures trace_id and span_id are safely extracted and propagated across HTTP, async, Kafka,
 * and workflow lifecycle events without ever trusting malformed or all-zero IDs.
 */
public final class TraceContextSupport {

    public static final String TRACEPARENT_HEADER = "traceparent";
    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String MDC_TRACE_ID = "trace_id";
    public static final String MDC_SPAN_ID = "span_id";

    private static final Pattern TRACEPARENT_PATTERN = Pattern.compile(
            "^([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-([0-9a-fA-F]{2})$"
    );
    private static final Pattern HEX_32 = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final Pattern HEX_16 = Pattern.compile("^[0-9a-fA-F]{16}$");
    private static final String ZERO_TRACE_ID = "00000000000000000000000000000000";
    private static final String ZERO_SPAN_ID = "0000000000000000";

    private TraceContextSupport() {
    }

    public record ParsedTraceparent(String traceId, String spanId, String flags) {
        public String asHeader() {
            return "00-" + traceId + "-" + spanId + "-" + flags;
        }
    }

    public static ParsedTraceparent parseTraceparent(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(raw.trim());
        if (!matcher.matches()) {
            return null;
        }
        String version = matcher.group(1).toLowerCase(Locale.ROOT);
        if ("ff".equals(version)) {
            return null;
        }
        String traceId = matcher.group(2).toLowerCase(Locale.ROOT);
        String spanId = matcher.group(3).toLowerCase(Locale.ROOT);
        String flags = matcher.group(4).toLowerCase(Locale.ROOT);
        if (ZERO_TRACE_ID.equals(traceId) || ZERO_SPAN_ID.equals(spanId)) {
            return null;
        }
        return new ParsedTraceparent(traceId, spanId, flags);
    }

    public static boolean isValidTraceId(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        return HEX_32.matcher(trimmed).matches() && !ZERO_TRACE_ID.equalsIgnoreCase(trimmed);
    }

    public static boolean isValidSpanId(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        return HEX_16.matcher(trimmed).matches() && !ZERO_SPAN_ID.equalsIgnoreCase(trimmed);
    }

    public static String normalizeTraceId(String raw) {
        return isValidTraceId(raw) ? raw.trim().toLowerCase(Locale.ROOT) : null;
    }

    public static String normalizeSpanId(String raw) {
        return isValidSpanId(raw) ? raw.trim().toLowerCase(Locale.ROOT) : null;
    }

    public static String resolveActiveTraceId() {
        Span span = Span.current();
        if (span != null) {
            SpanContext ctx = span.getSpanContext();
            if (ctx != null && ctx.isValid() && isValidTraceId(ctx.getTraceId())) {
                return ctx.getTraceId().toLowerCase(Locale.ROOT);
            }
        }
        return normalizeTraceId(MDC.get(MDC_TRACE_ID));
    }

    public static String resolveActiveSpanId() {
        Span span = Span.current();
        if (span != null) {
            SpanContext ctx = span.getSpanContext();
            if (ctx != null && ctx.isValid() && isValidSpanId(ctx.getSpanId())) {
                return ctx.getSpanId().toLowerCase(Locale.ROOT);
            }
        }
        return normalizeSpanId(MDC.get(MDC_SPAN_ID));
    }

    public static String resolveOutgoingTraceparent() {
        String traceId = resolveActiveTraceId();
        String spanId = resolveActiveSpanId();
        if (traceId == null || spanId == null) {
            return null;
        }
        Span span = Span.current();
        String flags = (span != null && span.getSpanContext() != null && span.getSpanContext().isSampled())
                ? "01"
                : "00";
        return "00-" + traceId + "-" + spanId + "-" + flags;
    }

    private static final TextMapGetter<HttpServletRequest> HTTP_SERVLET_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(HttpServletRequest carrier) {
            return carrier != null ? Collections.list(carrier.getHeaderNames()) : Collections.emptyList();
        }

        @Override
        public String get(HttpServletRequest carrier, String key) {
            return carrier != null && key != null ? carrier.getHeader(key) : null;
        }
    };

    /**
     * Extracts a validated W3C Trace Context from incoming HTTP headers into an OpenTelemetry Context.
     * Rejects malformed or all-zero traceparent headers before invoking W3CTraceContextPropagator.
     */
    public static Context extractValidHttpContext(HttpServletRequest request) {
        if (request == null || parseTraceparent(request.getHeader(TRACEPARENT_HEADER)) == null) {
            return null;
        }
        Context extracted = W3CTraceContextPropagator.getInstance()
                .extract(Context.current(), request, HTTP_SERVLET_GETTER);
        SpanContext sc = Span.fromContext(extracted).getSpanContext();
        return (sc != null && sc.isValid()) ? extracted : null;
    }
}
