package com.orynx.gateway.filter;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAuthenticationFilterTest {

    private static final KeyPair TEST_SECRET = generateRsa();
    private static final KeyPair OTHER_SECRET = generateRsa();

    private JwtAuthenticationFilter filter;

    private static KeyPair generateRsa() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(TEST_SECRET.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        GatewayJwksKeyResolver resolver = new GatewayJwksKeyResolver(
                null, "localhost", 300, 10, pubPem, "orynx-key-1", null);
        filter = new JwtAuthenticationFilter(resolver, null);
    }

    private String generateToken(String email, Long userId, long durationMs, KeyPair keyPair) {
        var builder = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + durationMs));

        if (userId != null) {
            builder.claim("userId", userId);
        }

        return builder.signWith(keyPair.getPrivate(), SignatureAlgorithm.RS256).compact();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/workflows",
            "/api/v1/workflows/1/cancel",
            "/api/v1/ai/plan",
            "/api/v1/analytics",
            "/api/v1/performance",
            "/api/v1/performance/summary",
            "/api/v1/performance/health",
            "/api/v1/timeline/1",
            "/api/v1/plans",
            "/api/v1/users/profile",
            "/api/v1/users/admin",
            "/actuator",
            "/actuator/env",
            "/actuator/env/",
            "//actuator/env",
            "/ACTUATOR/env",
            "/actuator;param=1/env",
            "/actuator/configprops",
            "/actuator/beans",
            "/actuator/mappings",
            "/actuator/heapdump",
            "/actuator/threaddump",
            "/actuator/loggers",
            "/actuator/conditions",
            "/actuator/scheduledtasks",
            "/actuator/shutdown",
            "/actuator/gateway/routes",
            "/actuator/health/custom"
    })
    @DisplayName("Should reject anonymous request to protected endpoint with 401")
    void shouldRejectAnonymousRequestToProtectedEndpoints(String path) {
        MockServerHttpRequest request = MockServerHttpRequest.get(URI.create("http://localhost" + path).toString()).build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain chain = ex -> Mono.empty();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Should reject anonymous POST request to /actuator/health with 401")
    void shouldRejectAnonymousPostToHealthEndpoint() {
        MockServerHttpRequest request = MockServerHttpRequest.post("/actuator/health").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain chain = ex -> Mono.empty();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/auth/health",
            "/api/v1/users/register",
            "/api/v1/users/login",
            "/api/v1/platform/health",
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness",
            "/ws",
            "/ws/info"
    })
    @DisplayName("Should permit public endpoints anonymously and strip spoofed identity headers")
    void shouldPermitPublicEndpointsAndStripSpoofedHeaders(String path) {
        MockServerHttpRequest request = MockServerHttpRequest.get(path)
                .header("X-User-Id", "999")
                .header("X-User-Email", "spoofed@orynx.io")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> downstreamExchange = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            downstreamExchange.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull(); // Not intercepted with error
        assertThat(downstreamExchange.get()).isNotNull();

        HttpHeaders downstreamHeaders = downstreamExchange.get().getRequest().getHeaders();
        assertThat(downstreamHeaders.getFirst("X-User-Id")).isNull();
        assertThat(downstreamHeaders.getFirst("X-User-Email")).isNull();
    }

    @Test
    @DisplayName("Should reject invalid signature JWT with 401")
    void shouldRejectInvalidSignatureToken() {
        String token = generateToken("attacker@orynx.io", 999L, 3600000L, OTHER_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/workflows")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain chain = ex -> Mono.empty();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Should reject expired JWT with 401")
    void shouldRejectExpiredToken() {
        String token = generateToken("user@orynx.io", 123L, -1000L, TEST_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/workflows")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain chain = ex -> Mono.empty();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Should reject token missing userId claim with 401")
    void shouldRejectTokenMissingUserIdClaim() {
        String token = generateToken("user@orynx.io", null, 3600000L, TEST_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/workflows")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain chain = ex -> Mono.empty();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Should authenticate valid JWT and inject verified X-User-Id downstream")
    void shouldPassAndInjectVerifiedHeadersWithValidToken() {
        String token = generateToken("user42@orynx.io", 42L, 3600000L, TEST_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/workflows")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> downstreamExchange = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            downstreamExchange.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull(); // Not intercepted with error
        assertThat(downstreamExchange.get()).isNotNull();

        HttpHeaders downstreamHeaders = downstreamExchange.get().getRequest().getHeaders();
        assertThat(downstreamHeaders.getFirst("X-User-Id")).isEqualTo("42");
        assertThat(downstreamHeaders.getFirst("X-User-Email")).isEqualTo("user42@orynx.io");
    }

    @Test
    @DisplayName("Should authenticate valid JWT on user profile endpoint and inject verified claims")
    void shouldAuthenticateProtectedUserEndpoint() {
        String token = generateToken("user99@orynx.io", 99L, 3600000L, TEST_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/users/profile")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> downstreamExchange = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            downstreamExchange.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(downstreamExchange.get()).isNotNull();

        HttpHeaders downstreamHeaders = downstreamExchange.get().getRequest().getHeaders();
        assertThat(downstreamHeaders.getFirst("X-User-Id")).isEqualTo("99");
        assertThat(downstreamHeaders.getFirst("X-User-Email")).isEqualTo("user99@orynx.io");
    }

    @Test
    @DisplayName("Should overwrite spoofed client X-User-Id with verified identity from JWT")
    void shouldOverwriteClientSuppliedHeadersOnProtectedEndpoint() {
        String token = generateToken("legit@orynx.io", 100L, 3600000L, TEST_SECRET);

        MockServerHttpRequest request = MockServerHttpRequest.get("/api/v1/workflows")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", "999") // Client spoof attempt
                .header("X-User-Email", "attacker@orynx.io")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerWebExchange> downstreamExchange = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            downstreamExchange.set(ex);
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(downstreamExchange.get()).isNotNull();

        HttpHeaders downstreamHeaders = downstreamExchange.get().getRequest().getHeaders();
        assertThat(downstreamHeaders.getFirst("X-User-Id")).isEqualTo("100");
        assertThat(downstreamHeaders.getFirst("X-User-Email")).isEqualTo("legit@orynx.io");
    }

    @Test
    @DisplayName("Should allow connector OAuth callback and ingress without JWT while protecting authorize")
    void shouldEnforceConnectorOAuthAndIngressPublicBoundary() {
        AtomicReference<ServerWebExchange> callbackDownstream = new AtomicReference<>();
        MockServerWebExchange callbackEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/connectors/oauth/google/callback?code=x&state=y").build()
        );
        filter.filter(callbackEx, ex -> {
            callbackDownstream.set(ex);
            return Mono.empty();
        }).block();
        assertThat(callbackEx.getResponse().getStatusCode()).isNull();
        assertThat(callbackDownstream.get()).isNotNull();

        MockServerWebExchange authorizeEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/connectors/oauth/google/authorize").build()
        );
        filter.filter(authorizeEx, ex -> Mono.empty()).block();
        assertThat(authorizeEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        AtomicReference<ServerWebExchange> ingressDownstream = new AtomicReference<>();
        MockServerWebExchange ingressEx = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/connectors/ingress/github/sub_1").build()
        );
        filter.filter(ingressEx, ex -> {
            ingressDownstream.set(ex);
            return Mono.empty();
        }).block();
        assertThat(ingressEx.getResponse().getStatusCode()).isNull();
        assertThat(ingressDownstream.get()).isNotNull();
    }

    @Test
    @DisplayName("Should allow only /api/v1/http-triggers/invoke/ without JWT while protecting admin endpoints and blocking traversal")
    void shouldEnforceHttpSyncTriggerPublicVsAdminBoundary() {
        AtomicReference<ServerWebExchange> invokeDownstream = new AtomicReference<>();
        MockServerWebExchange invokeEx = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/http-triggers/invoke/order-calc").build()
        );
        filter.filter(invokeEx, ex -> {
            invokeDownstream.set(ex);
            return Mono.empty();
        }).block();
        assertThat(invokeEx.getResponse().getStatusCode()).isNull();
        assertThat(invokeDownstream.get()).isNotNull();

        for (String protectedPath : new String[]{
                "/api/v1/http-triggers",
                "/api/v1/http-triggers/12",
                "/api/v1/http-triggers/12/enable",
                "/api/v1/http-triggers/12/disable",
                "/api/v1/http-triggers/12/rotate-key",
                "/api/v1/http-triggers/invoke/../12",
                "/api/v1/http-triggers/invoke/%2e%2e/12",
                "/api/v1/http-triggers/invoke/%252e%252e/12",
                "/api/v1/http-triggers/invoke/%25252e%25252e/12",
                "/api/v1/http-triggers/invoke/%2E%2e/12",
                "/api/v1/http-triggers/invoke/foo%2fbar",
                "/api/v1/http-triggers/invoke/foo%5cbar",
                "/api/v1/http-triggers/invoke/foo\\bar",
                "/api/v1/http-triggers/invoke;x=1/order-calc"
        }) {
            MockServerWebExchange ex = MockServerWebExchange.from(
                    MockServerHttpRequest.post(protectedPath.replace("\\", "%5C")).build()
            );
            filter.filter(ex, e -> Mono.empty()).block();
            assertThat(ex.getResponse().getStatusCode())
                    .as("path %s must require JWT", protectedPath)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        // Malformed / excessive percent encoding fails closed directly in GatewayJwtSupport
        assertThat(GatewayJwtSupport.hasPathTraversalOrMatrixSegment("/api/v1/http-triggers/invoke/%zz/12")).isTrue();
        assertThat(GatewayJwtSupport.hasPathTraversalOrMatrixSegment("/api/v1/http-triggers/invoke/%2525252e%2525252e/12")).isTrue();
        assertThat(GatewayJwtSupport.hasPathTraversalOrMatrixSegment("/api/v1/http-triggers/invoke/order-calc")).isFalse();
    }
}
