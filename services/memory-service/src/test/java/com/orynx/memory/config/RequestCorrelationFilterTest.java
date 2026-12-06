package com.orynx.memory.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestCorrelationFilterTest {

    private final RequestCorrelationFilter filter = new RequestCorrelationFilter();

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void propagatesSanitizedCorrelationHeadersAndTraceparentAndCleansUpMdc() throws Exception {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String spanId = "00f067aa0ba902b7";

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/memory");
        request.addHeader("X-Request-ID", "req-123");
        request.addHeader("X-Correlation-ID", "corr-456");
        request.addHeader("traceparent", "00-" + traceId + "-" + spanId + "-01");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> mdcReq = new AtomicReference<>();
        AtomicReference<String> mdcCorr = new AtomicReference<>();
        AtomicReference<String> mdcTrace = new AtomicReference<>();
        AtomicReference<String> mdcSpan = new AtomicReference<>();

        FilterChain chain = (req, res) -> {
            mdcReq.set(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY));
            mdcCorr.set(MDC.get(RequestCorrelationFilter.CORRELATION_ID_MDC_KEY));
            mdcTrace.set(MDC.get("trace_id"));
            mdcSpan.set(MDC.get("span_id"));
        };

        filter.doFilter(request, response, chain);

        assertThat(mdcReq.get()).isEqualTo("req-123");
        assertThat(mdcCorr.get()).isEqualTo("corr-456");
        assertThat(mdcTrace.get()).isEqualTo(traceId);
        assertThat(mdcSpan.get()).isEqualTo(spanId);
        assertThat(response.getHeader("X-Trace-Id")).isEqualTo(traceId);

        assertThat(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY)).isNull();
        assertThat(MDC.get(RequestCorrelationFilter.CORRELATION_ID_MDC_KEY)).isNull();
        assertThat(MDC.get("trace_id")).isNull();
        assertThat(MDC.get("span_id")).isNull();
    }

    @Test
    void rejectsUnsafeOversizedIdsAndInvalidTraceparent() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/memory");
        request.addHeader("X-Request-ID", "bad\nheader\rvalue");
        request.addHeader("X-Correlation-ID", "x".repeat(129));
        request.addHeader("traceparent", "ff-00000000000000000000000000000000-0000000000000000-01");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> mdcReq = new AtomicReference<>("non-null");
        AtomicReference<String> mdcCorr = new AtomicReference<>("non-null");
        AtomicReference<String> mdcTrace = new AtomicReference<>("non-null");

        filter.doFilter(request, response, (req, res) -> {
            mdcReq.set(MDC.get(RequestCorrelationFilter.REQUEST_ID_MDC_KEY));
            mdcCorr.set(MDC.get(RequestCorrelationFilter.CORRELATION_ID_MDC_KEY));
            mdcTrace.set(MDC.get("trace_id"));
        });

        assertThat(mdcReq.get()).isNull();
        assertThat(mdcCorr.get()).isNull();
        assertThat(mdcTrace.get()).isNull();
        assertThat(response.getHeader("X-Trace-Id")).isNull();
    }
}
