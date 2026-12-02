package com.orynx.gateway;

import com.orynx.gateway.filter.JwtAuthenticationFilter;
import com.orynx.gateway.ratelimit.GatewayRateLimitFilter;
import com.orynx.gateway.ratelimit.GatewayRateLimitService;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayRateLimitTest {

    @Test
    @SuppressWarnings("unchecked")
    void enforcesLimitAndReturns429WithRateLimitHeaders() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(1L, 60_000L)))
                .thenReturn(Flux.just(List.of(2L, 59_000L)))
                .thenReturn(Flux.just(List.of(3L, 58_000L)));

        GatewayRateLimitService service = new GatewayRateLimitService(
                redis, null, true, false, "orynx:test:rl:", 1000L, 60L, 2L, 2L, 2L
        );
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(service);

        AtomicBoolean passed = new AtomicBoolean(false);
        GatewayFilterChain chain = (ServerWebExchange ex) -> {
            passed.set(true);
            return Mono.empty();
        };

        // Request 1 & 2 allowed
        for (int i = 0; i < 2; i++) {
            passed.set(false);
            MockServerWebExchange ex = MockServerWebExchange.from(
                    MockServerHttpRequest.get("/api/v1/workflows")
                            .header("X-User-Id", "42")
                            .build()
            );
            filter.filter(ex, chain).block();
            assertThat(passed.get()).isTrue();
            assertThat(ex.getResponse().getHeaders().getFirst(GatewayRateLimitFilter.HEADER_LIMIT)).isEqualTo("2");
        }

        // Request 3 exceeds limit -> 429 Too Many Requests + Retry-After
        passed.set(false);
        MockServerWebExchange ex3 = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header("X-User-Id", "42")
                        .build()
        );
        filter.filter(ex3, chain).block();
        assertThat(passed.get()).isFalse();
        assertThat(ex3.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(ex3.getResponse().getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(ex3.getResponse().getHeaders().getFirst(GatewayRateLimitFilter.HEADER_REMAINING)).isEqualTo("0");
    }

    @Test
    void handlesRedisUnavailableAccordingToFailClosedSetting() {
        // Fail-open (default) allows request with degraded header
        GatewayRateLimitService failOpen = new GatewayRateLimitService(
                null, null, true, false, "orynx:test:rl:", 1000L, 60L, 10L, 10L, 10L
        );
        GatewayRateLimitFilter openFilter = new GatewayRateLimitFilter(failOpen);
        AtomicBoolean passed = new AtomicBoolean(false);
        MockServerWebExchange exOpen = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/analytics").build()
        );
        openFilter.filter(exOpen, ex -> {
            passed.set(true);
            return Mono.empty();
        }).block();
        assertThat(passed.get()).isTrue();
        assertThat(exOpen.getResponse().getHeaders().getFirst(GatewayRateLimitFilter.HEADER_STATUS))
                .isEqualTo("degraded");

        // Fail-closed returns 503 Service Unavailable
        GatewayRateLimitService failClosed = new GatewayRateLimitService(
                null, null, true, true, "orynx:test:rl:", 1000L, 60L, 10L, 10L, 10L
        );
        GatewayRateLimitFilter closedFilter = new GatewayRateLimitFilter(failClosed);
        passed.set(false);
        MockServerWebExchange exClosed = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/analytics").build()
        );
        closedFilter.filter(exClosed, ex -> {
            passed.set(true);
            return Mono.empty();
        }).block();
        assertThat(passed.get()).isFalse();
        assertThat(exClosed.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void webhookIngressIsPublicAtGatewayWhileWebhookTriggersRequireJwt() {
        JwtAuthenticationFilter jwtFilter = new JwtAuthenticationFilter(null, null);
        AtomicBoolean passed = new AtomicBoolean(false);
        GatewayFilterChain chain = ex -> {
            passed.set(true);
            return Mono.empty();
        };

        // Ingress endpoint bypasses JWT filter (authenticated via HMAC signature in orchestrator)
        MockServerWebExchange ingestEx = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/webhooks/ingest/github-push").build()
        );
        jwtFilter.filter(ingestEx, chain).block();
        assertThat(passed.get()).isTrue();

        // Trigger management endpoint requires JWT
        passed.set(false);
        MockServerWebExchange triggerEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/webhooks/triggers").build()
        );
        jwtFilter.filter(triggerEx, chain).block();
        assertThat(passed.get()).isFalse();
        assertThat(triggerEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // Path traversal from ingest to triggers must be rejected (401)
        passed.set(false);
        MockServerWebExchange traversalEx = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/webhooks/ingest/../triggers").build()
        );
        jwtFilter.filter(traversalEx, chain).block();
        assertThat(passed.get()).isFalse();
        assertThat(traversalEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rateLimitTierClassificationResistsPathNormalizationBypassAndSanitizesKeys() {
        // S59-AUD-03: case, trailing slash, double slash, and matrix params still map to auth tier
        assertThat(GatewayRateLimitFilter.classifyTier("/API/V1/USERS/LOGIN")).isEqualTo("auth");
        assertThat(GatewayRateLimitFilter.classifyTier("/api/v1/users/login/")).isEqualTo("auth");
        assertThat(GatewayRateLimitFilter.classifyTier("//api/v1/users/register;foo=bar")).isEqualTo("auth");
        assertThat(GatewayRateLimitFilter.classifyTier("/api/v1/webhooks/ingest/my-hook")).isEqualTo("webhook_ingest");

        // Unsanitized / oversized triggerKey falls back to "invalid"
        MockServerHttpRequest badKeyReq = MockServerHttpRequest.post(
                "/api/v1/webhooks/ingest/" + "a".repeat(100)).build();
        String idOversized = GatewayRateLimitFilter.resolveIdentity(
                badKeyReq, "webhook_ingest", "/api/v1/webhooks/ingest/" + "a".repeat(100));
        assertThat(idOversized).startsWith("trigger:invalid:ip:");

        MockServerHttpRequest colonKeyReq = MockServerHttpRequest.post(
                "/api/v1/webhooks/ingest/foo:bar").build();
        String idColon = GatewayRateLimitFilter.resolveIdentity(
                colonKeyReq, "webhook_ingest", "/api/v1/webhooks/ingest/foo:bar");
        assertThat(idColon).startsWith("trigger:invalid:ip:");
    }
}
