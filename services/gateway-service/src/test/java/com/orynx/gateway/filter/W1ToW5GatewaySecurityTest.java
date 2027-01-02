package com.orynx.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Workstream E: Verify Gateway auth boundary across W1-W5 routes.
 */
class W1ToW5GatewaySecurityTest {

    @Test
    void protectsAllW1ToW5EndpointsBlocksInternalAndAllowsSignedBillingWebhooks() {
        GatewayJwksKeyResolver resolver = mockResolverReturningNull();
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(resolver, null);

        // Protected W1-W5 endpoints MUST return 401 when unauthenticated
        for (String path : new String[]{
                "/api/v1/artifacts",
                "/api/v1/plugins",
                "/api/v1/runtimes",
                "/api/v1/notifications",
                "/api/v1/billing/orgs/acme/subscription",
                "/api/v1/intelligence/world",
                "/api/v1/memory/graph",
                "/api/v1/ai/command"
        }) {
            MockServerWebExchange ex = MockServerWebExchange.from(
                    MockServerHttpRequest.get(path)
                            .header("X-User-Id", "999")
                            .header("X-Role", "ADMIN")
                            .build()
            );
            AtomicBoolean forwarded = new AtomicBoolean(false);
            filter.filter(ex, chain -> {
                forwarded.set(true);
                return Mono.empty();
            }).block();
            assertFalse(forwarded.get(), "Unauthenticated request must not forward: " + path);
            assertEquals(HttpStatus.UNAUTHORIZED, ex.getResponse().getStatusCode(), "Expected 401 for " + path);
        }

        // Internal path MUST be blocked (404)
        MockServerWebExchange internal = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/internal/ownership/workflow/1").build()
        );
        AtomicBoolean internalForwarded = new AtomicBoolean(false);
        filter.filter(internal, chain -> {
            internalForwarded.set(true);
            return Mono.empty();
        }).block();
        assertFalse(internalForwarded.get());
        assertEquals(HttpStatus.NOT_FOUND, internal.getResponse().getStatusCode());

        // Billing webhook MUST pass through (HMAC verified inside BillingController) with spoofed headers stripped
        MockServerWebExchange wh = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/billing/webhooks/stripe")
                        .header("X-User-Id", "1")
                        .header("X-Role", "ADMIN")
                        .header("X-Service-Auth", "spoofed")
                        .build()
        );
        AtomicBoolean whForwarded = new AtomicBoolean(false);
        filter.filter(wh, chain -> {
            whForwarded.set(true);
            assertNull(chain.getRequest().getHeaders().getFirst("X-User-Id"));
            assertNull(chain.getRequest().getHeaders().getFirst("X-Role"));
            assertNull(chain.getRequest().getHeaders().getFirst("X-Service-Auth"));
            return Mono.empty();
        }).block();
        assertTrue(whForwarded.get(), "Billing webhook must reach controller for HMAC verification");
    }

    private static GatewayJwksKeyResolver mockResolverReturningNull() {
        return new GatewayJwksKeyResolver("http://localhost:8081/.well-known/jwks.json", "localhost", 300, 10, "", "k1", null);
    }
}
