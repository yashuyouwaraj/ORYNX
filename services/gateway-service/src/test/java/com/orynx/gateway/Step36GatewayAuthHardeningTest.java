package com.orynx.gateway;

import com.orynx.gateway.filter.JwtAuthenticationFilter;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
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

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "jwt.secret=step36-gateway-jwt-hardening-secret-at-least-32-bytes!!"
})
class Step36GatewayAuthHardeningTest {

    private static final String SECRET = "step36-gateway-jwt-hardening-secret-at-least-32-bytes!!";

    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;

    @Test
    void authAdminRouteIsRegistered() {
        List<String> routeIds = routeDefinitionLocator.getRouteDefinitions()
                .map(RouteDefinition::getId)
                .collectList()
                .block();
        assertThat(routeIds).contains("auth-admin");
    }

    @Test
    void gateway_enforcesIssuerAudienceAlgorithmAndAdminRbacOnAuthAdminRoutes() {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(SECRET);
        AtomicReference<ServerWebExchange> passed = new AtomicReference<>();
        GatewayFilterChain chain = ex -> {
            passed.set(ex);
            return Mono.empty();
        };

        // 1. Valid hardened JWT (HS256, iss=orynx-auth, aud=orynx-platform, ADMIN) -> allowed on /api/v1/admin/auth/**
        String validAdmin = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 1L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange okReq = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/admin/auth/users/2/role")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + validAdmin));
        filter.filter(okReq, chain).block();
        assertThat(passed.get()).isNotNull();

        // 2. USER token on /api/v1/admin/auth/** -> 403
        passed.set(null);
        String userTok = Jwts.builder()
                .setSubject("u@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 2L)
                .claim("role", "USER")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange userReq = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/admin/auth/users/2/role")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok));
        filter.filter(userReq, chain).block();
        assertThat(userReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(passed.get()).isNull();

        // 3. Wrong issuer -> 401
        String badIss = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("forged-issuer")
                .setAudience("orynx-platform")
                .claim("userId", 1L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange badIssReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + badIss));
        filter.filter(badIssReq, chain).block();
        assertThat(badIssReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 4. Wrong audience -> 401
        String badAud = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("other-app")
                .claim("userId", 1L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange badAudReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + badAud));
        filter.filter(badAudReq, chain).block();
        assertThat(badAudReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 5. Missing exp claim -> 401 (S36-AUD-02)
        String noExp = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 1L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange noExpReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + noExp));
        filter.filter(noExpReq, chain).block();
        assertThat(noExpReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 6. alg=none unsigned JWT -> 401
        String hdr = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin@orynx.local\",\"userId\":1,\"role\":\"ADMIN\",\"exp\":4102444800}"
                        .getBytes(StandardCharsets.UTF_8));
        MockServerWebExchange algNoneReq = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + hdr + "." + body + "."));
        filter.filter(algNoneReq, chain).block();
        assertThat(algNoneReq.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
