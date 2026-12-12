package com.orynx.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @Test
    void generatesValidRequestAndCorrelationIdsWhenAbsent() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/workflows").build());
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            captured.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        String reqId = captured.get().getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
        String corrId = captured.get().getRequest().getHeaders().getFirst(CorrelationIdFilter.CORRELATION_HEADER);
        assertThat(reqId).isNotBlank();
        assertThat(corrId).isEqualTo(reqId);
        assertThat(captured.get().getResponse().getHeaders().getFirst(CorrelationIdFilter.HEADER)).isEqualTo(reqId);
        assertThat(captured.get().getResponse().getHeaders().getFirst(CorrelationIdFilter.CORRELATION_HEADER)).isEqualTo(corrId);
    }

    @Test
    void rejectsMalformedCrlfHeadersAndReplacesWithSafeUuid() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(CorrelationIdFilter.HEADER, "bad-id\r\nInjected: evil")
                        .header(CorrelationIdFilter.CORRELATION_HEADER, "x".repeat(200))
                        .build()
        );
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        filter.filter(exchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        String reqId = captured.get().getRequest().getHeaders().getFirst(CorrelationIdFilter.HEADER);
        String corrId = captured.get().getRequest().getHeaders().getFirst(CorrelationIdFilter.CORRELATION_HEADER);
        assertThat(reqId).doesNotContain("\r", "\n", "Injected");
        assertThat(corrId).isEqualTo(reqId);
    }

    @Test
    void validTraceparentReturnsLowercaseTraceId() {
        String traceparent = "00-abcdef1234567890abcdef1234567890-1234567890abcdef-01";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isEqualTo("abcdef1234567890abcdef1234567890");
    }

    @Test
    void allZeroTraceIdReturnsNull() {
        String traceparent = "00-00000000000000000000000000000000-1234567890abcdef-01";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isNull();
    }

    @Test
    void allZeroParentIdReturnsNull() {
        String traceparent = "00-abcdef1234567890abcdef1234567890-0000000000000000-01";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isNull();
    }

    @Test
    void versionFfReturnsNull() {
        String traceparent = "ff-abcdef1234567890abcdef1234567890-1234567890abcdef-01";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isNull();

        String traceparentUpper = "FF-abcdef1234567890abcdef1234567890-1234567890abcdef-01";
        String resultUpper = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparentUpper);
        assertThat(resultUpper).isNull();
    }

    @Test
    void uppercaseHexReturnsLowercaseTraceId() {
        String traceparent = "00-ABCDEF1234567890ABCDEF1234567890-1234567890ABCDEF-01";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isEqualTo("abcdef1234567890abcdef1234567890");
    }

    @Test
    void surroundingWhitespaceIsTrimmed() {
        String traceparent = " 00-abcdef1234567890abcdef1234567890-1234567890abcdef-01 ";
        String result = CorrelationIdFilter.extractTraceIdFromTraceparent(traceparent);
        assertThat(result).isEqualTo("abcdef1234567890abcdef1234567890");
    }

    @Test
    void invalidTraceparentDoesNotSetResponseTraceId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header("traceparent", "ff-abcdef1234567890abcdef1234567890-1234567890abcdef-01")
                        .build()
        );
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();

        filter.filter(exchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        assertThat(captured.get().getResponse().getHeaders().getFirst("X-Trace-Id")).isNull();
    }

    @Test
    void duplicateRequestIdHeadersUseFirstValueAndForwardOneValue() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(CorrelationIdFilter.HEADER, "first-request", "second-request")
                        .build()
        );
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();

        filter.filter(exchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        assertThat(captured.get().getRequest().getHeaders().get(CorrelationIdFilter.HEADER))
                .containsExactly("first-request");
        assertThat(captured.get().getResponse().getHeaders().get(CorrelationIdFilter.HEADER))
                .containsExactly("first-request");
    }
}
