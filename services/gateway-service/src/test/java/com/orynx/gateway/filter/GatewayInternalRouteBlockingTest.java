package com.orynx.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class GatewayInternalRouteBlockingTest {

    @Test
    void blocksInternalMemoryAndOwnershipPathsAtGatewayEdge() {
        GatewayJwksKeyResolver resolver = mock(GatewayJwksKeyResolver.class);
        GatewayRedisRevocationService revocation = mock(GatewayRedisRevocationService.class);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(resolver, revocation);

        String[] blockedPaths = new String[]{
                "/api/v1/memory/internal/snapshots",
                "/api/v1/internal/ownership/workflows/1",
                "/api/v1/memory/internal",
                "/api/v1/internal",
                "/api/v1/memory/%69nternal/snapshots",
                "/api/v1/memory/%2569nternal/snapshots",
                "/api/v1/memory%2finternal/snapshots",
                "//api/v1/memory//internal/snapshots",
                "/api/v1/memory/./internal/snapshots",
                "/api/v1/memory/foo/../internal/snapshots",
                "/api/v1/memory;x=1/internal/snapshots",
                "/api/v1/memory/internal;x=1/snapshots",
                "/API/V1/MEMORY/INTERNAL/snapshots",
                "/api/v1/memory%5cinternal/snapshots"
        };

        for (HttpMethod method : new HttpMethod[]{HttpMethod.GET, HttpMethod.POST}) {
            for (String blockedPath : blockedPaths) {
                MockServerHttpRequest req = MockServerHttpRequest
                        .method(method, URI.create("http://localhost" + blockedPath))
                        .header("X-Service-Auth", "spoofed")
                        .header("Authorization", "Bearer anything")
                        .build();
                MockServerWebExchange exchange = MockServerWebExchange.from(req);
                GatewayFilterChain chain = mock(GatewayFilterChain.class);

                filter.filter(exchange, chain).block();

                assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode(),
                        "Expected 404 for blocked internal path [" + method + "]: " + blockedPath);
                verifyNoInteractions(chain);
            }
        }
    }

    @Test
    void nonInternalMemoryPathFallsThroughToJwtAuthentication() {
        GatewayJwksKeyResolver resolver = mock(GatewayJwksKeyResolver.class);
        GatewayRedisRevocationService revocation = mock(GatewayRedisRevocationService.class);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(resolver, revocation);

        MockServerHttpRequest req = MockServerHttpRequest
                .method(HttpMethod.GET, URI.create("http://localhost/api/v1/memory"))
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(req);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);

        filter.filter(exchange, chain).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        verifyNoInteractions(chain);
    }
}
