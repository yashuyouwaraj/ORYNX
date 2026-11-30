package com.orynx.gateway;

import com.orynx.gateway.filter.GatewayJwksKeyResolver;
import com.orynx.gateway.filter.JwtAuthenticationFilter;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "orynx.jwt.revocation.enabled=false"
})
class Step34GatewayAdminOutboxSecurityTest {

    private static final KeyPair KEY_PAIR = generateRsa();

    private static KeyPair generateRsa() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JwtAuthenticationFilter newRs256Filter() {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        GatewayJwksKeyResolver resolver = new GatewayJwksKeyResolver(
                null, "localhost", 300, 10, pubPem, "orynx-key-1", null);
        return new JwtAuthenticationFilter(resolver, null);
    }

    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;

    @Test
    void routes_orchestratorAndExecutionAdminOutboxRoutesAreRegistered() {
        List<String> routeIds = routeDefinitionLocator.getRouteDefinitions()
                .map(RouteDefinition::getId)
                .collectList()
                .block();
        assertThat(routeIds).contains("orchestrator-outbox-admin", "execution-outbox-admin");
    }

    @Test
    void filter_enforcesAdminRoleOnAdminRoutesWhilePreservingUserWorkflowRoutes() {
        JwtAuthenticationFilter filter = newRs256Filter();
        AtomicReference<ServerWebExchange> passed = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            passed.set(ex);
            return Mono.empty();
        };

        // 1. Missing token on admin route -> 401
        MockServerWebExchange noAuth = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/admin/outbox/execution/summary"));
        filter.filter(noAuth, chain).block();
        assertThat(noAuth.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(passed.get()).isNull();

        // 2. USER token (even with spoofed X-Role: ADMIN) on admin route -> 403
        String userTok = signToken(2L, "user@orynx.local", "USER", 60_000L);
        MockServerWebExchange userAdminReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok)
                        .header("X-Role", "ADMIN"));
        filter.filter(userAdminReq, chain).block();
        assertThat(userAdminReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(passed.get()).isNull();

        // 3. ADMIN token on admin route -> permitted and spoofed X-Role stripped
        String adminTok = signToken(1L, "admin@orynx.local", "ADMIN", 60_000L);
        MockServerWebExchange adminReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .header("X-Role", "SPOOFED"));
        filter.filter(adminReq, chain).block();
        assertThat(passed.get()).isNotNull();
        assertThat(passed.get().getRequest().getHeaders().getFirst("X-Role")).isNull();
        assertThat(passed.get().getRequest().getHeaders().getFirst("X-User-Id")).isEqualTo("1");

        // 4. USER token on ordinary workflow route -> still permitted!
        passed.set(null);
        MockServerWebExchange userWfReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok));
        filter.filter(userWfReq, chain).block();
        assertThat(passed.get()).isNotNull();

        // 5. Percent-encoded, double-encoded, uppercase, and matrix-segment admin paths cannot bypass ADMIN gate (AUD-001)
        for (String bypassPath : List.of(
                "/api/v1/%61dmin/outbox/execution/summary",
                "/api/v1/%2561dmin/outbox/execution/summary",
                "/api/v1/ADMIN/outbox/execution/summary",
                "/api/v1/admin;v=1/outbox/execution/summary"
        )) {
            passed.set(null);
            MockServerWebExchange bypassReq = MockServerWebExchange.from(
                    MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET, java.net.URI.create(bypassPath))
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok));
            filter.filter(bypassReq, chain).block();
            assertThat(bypassReq.getResponse().getStatusCode())
                    .as("Expected 403 for USER on %s", bypassPath)
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(passed.get()).isNull();
        }

        // 6. Public-prefix path traversal cannot bypass Gateway auth (AUD-001)
        passed.set(null);
        MockServerWebExchange traversalNoAuth = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/platform/../admin/outbox/orchestrator/summary"));
        filter.filter(traversalNoAuth, chain).block();
        assertThat(traversalNoAuth.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(passed.get()).isNull();

        // 7. Non-String roles claim element cannot escalate privilege (AUD-005)
        String weirdRolesTok = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("u@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 5L)
                .claim("roles", List.of(java.util.Map.of("role", "ADMIN")))
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        passed.set(null);
        MockServerWebExchange weirdRolesReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + weirdRolesTok));
        filter.filter(weirdRolesReq, chain).block();
        assertThat(weirdRolesReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(passed.get()).isNull();
    }

    private String signToken(Long userId, String email, String role, long ttlMs) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", userId)
                .claim("role", role)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + ttlMs))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }
}
