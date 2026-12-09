package com.orynx.gateway;

import com.orynx.gateway.filter.GatewayJwksKeyResolver;
import com.orynx.gateway.filter.JwtAuthenticationFilter;
import com.orynx.gateway.ratelimit.GatewayRateLimitFilter;
import com.orynx.gateway.ratelimit.GatewayRateLimitService;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FormGatewaySecurityAndRateLimitTest {

    @Test
    void publicFormEndpointsBypassJwtWhileFormTriggerManagementRequiresJwt() {
        GatewayJwksKeyResolver keyResolver = mock(GatewayJwksKeyResolver.class);
        JwtAuthenticationFilter authFilter = new JwtAuthenticationFilter(keyResolver, null);

        AtomicBoolean passed = new AtomicBoolean(false);
        GatewayFilterChain chain = (ServerWebExchange ex) -> {
            passed.set(true);
            return Mono.empty();
        };

        // Public metadata endpoint allowed without JWT
        passed.set(false);
        MockServerWebExchange publicGet = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/forms/public/contact-intake")
                        .header("X-User-Id", "999")
                        .build()
        );
        authFilter.filter(publicGet, chain).block();
        assertThat(passed.get()).isTrue();

        // Public submit endpoint allowed without JWT
        passed.set(false);
        MockServerWebExchange publicSubmit = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/forms/submit/contact-intake").build()
        );
        authFilter.filter(publicSubmit, chain).block();
        assertThat(passed.get()).isTrue();

        // Authenticated management endpoint rejects missing JWT with 401
        passed.set(false);
        MockServerWebExchange unauthMgmt = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/forms/triggers").build()
        );
        authFilter.filter(unauthMgmt, chain).block();
        assertThat(passed.get()).isFalse();
        assertThat(unauthMgmt.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void formSubmitRateLimitClassifiesTierAndEnforcesLimit() {
        assertThat(GatewayRateLimitFilter.classifyTier("/api/v1/forms/submit/contact-intake"))
                .isEqualTo("form_submit");

        MockServerHttpRequest req = MockServerHttpRequest.post("/api/v1/forms/submit/contact-intake")
                .remoteAddress(new InetSocketAddress("10.0.0.5", 12345))
                .build();
        assertThat(GatewayRateLimitFilter.resolveIdentity(req, "form_submit", "/api/v1/forms/submit/contact-intake"))
                .isEqualTo("form:contact-intake:ip:10.0.0.5");

        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.just(List.of(1L, 60_000L)))
                .thenReturn(Flux.just(List.of(2L, 59_000L)));

        GatewayRateLimitService service = new GatewayRateLimitService(
                redis, null, true, false, "orynx:test:rl:", 1000L, 60L, 100L, 20L, 60L, 1L
        );
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(service);

        AtomicBoolean passed = new AtomicBoolean(false);
        GatewayFilterChain chain = (ServerWebExchange ex) -> {
            passed.set(true);
            return Mono.empty();
        };

        MockServerWebExchange ex1 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/forms/submit/contact-intake").build()
        );
        filter.filter(ex1, chain).block();
        assertThat(passed.get()).isTrue();
        assertThat(ex1.getResponse().getHeaders().getFirst(GatewayRateLimitFilter.HEADER_LIMIT)).isEqualTo("1");

        passed.set(false);
        MockServerWebExchange ex2 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/forms/submit/contact-intake").build()
        );
        filter.filter(ex2, chain).block();
        assertThat(passed.get()).isFalse();
        assertThat(ex2.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }
}
