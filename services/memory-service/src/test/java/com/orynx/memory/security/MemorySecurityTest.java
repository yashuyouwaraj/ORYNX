package com.orynx.memory.security;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MemorySecurityTest {

    @Test
    void jwksResolverFetchesKeyOverHttpValidatesJwtAndBlocksSsrfHost() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        RSAPrivateKey privateKey = (RSAPrivateKey) kp.getPrivate();
        RSAPublicKey publicKey = (RSAPublicKey) kp.getPublic();

        String n = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(publicKey.getModulus().toByteArray()));
        String e = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(publicKey.getPublicExponent().toByteArray()));
        String jwksJson = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"mem-k1\",\"n\":\"" + n + "\",\"e\":\"" + e + "\"}]}";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/jwks.json", exchange -> {
            byte[] body = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            String jwksUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/.well-known/jwks.json";
            MemoryJwksKeyResolver resolver = new MemoryJwksKeyResolver(jwksUrl, "127.0.0.1,localhost", 300, 1, null, null, null);
            MemoryJwtService jwtService = new MemoryJwtService(resolver, null);

            String jwt = Jwts.builder()
                    .setHeaderParam("kid", "mem-k1")
                    .setSubject("u7@orynx.test")
                    .setIssuer("orynx-auth")
                    .setAudience("orynx-platform")
                    .setId("jti-7")
                    .claim("userId", 7L)
                    .setIssuedAt(Date.from(Instant.now().minusSeconds(5)))
                    .setExpiration(Date.from(Instant.now().plusSeconds(300)))
                    .signWith(privateKey, SignatureAlgorithm.RS256)
                    .compact();

            Claims claims = jwtService.parseAndValidateToken(jwt);
            assertEquals(7L, MemoryJwtService.extractUserId(claims));
        } finally {
            server.stop(0);
        }

        assertThrows(IllegalArgumentException.class, () -> new MemoryJwksKeyResolver(
                "http://169.254.169.254/latest/meta-data", "auth-service,localhost", 300, 10, null, null, null
        ));
    }

    @Test
    void redisRevocationServiceEnforcesJtiValidAfterAndFailClosed() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        MemoryRedisRevocationService svc = new MemoryRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );
        String jtiKey = "orynx:auth:revoked:jti:" + MemoryRedisRevocationService.sha256Hex("j1");
        when(redisTemplate.hasKey(jtiKey)).thenReturn(false);
        when(valueOps.get("orynx:auth:revoked:user:9:valid_after")).thenReturn(null);
        assertEquals(MemoryRedisRevocationService.Status.VALID, svc.checkRevocation("j1", 9L, Instant.now()));

        when(redisTemplate.hasKey(jtiKey)).thenReturn(true);
        assertEquals(MemoryRedisRevocationService.Status.REVOKED, svc.checkRevocation("j1", 9L, Instant.now()));

        when(redisTemplate.hasKey(anyString())).thenThrow(new RuntimeException("Redis down"));
        assertEquals(MemoryRedisRevocationService.Status.INFRA_UNAVAILABLE, svc.checkRevocation("j1", 9L, Instant.now()));
    }

    @Test
    void orchestratorOwnershipClientVerifiesWorkflowExecutionAgentAndFailsClosed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/workflows/10", ex -> { ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/api/v1/workflows/99", ex -> { ex.sendResponseHeaders(404, -1); ex.close(); });
        server.createContext("/api/v1/workflows/10/executions/500", ex -> { ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/api/v1/executions/500", ex -> { ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/api/v1/agents/by-key/planner", ex -> {
            byte[] b = "{\"agentKey\":\"planner\",\"status\":\"ACTIVE\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/api/v1/agents/by-key/retired", ex -> {
            byte[] b = "{\"agentKey\":\"retired\",\"status\":\"DISABLED\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/api/v1/internal/ownership/executions/500", ex -> {
            boolean ok = "svc-secret".equals(ex.getRequestHeaders().getFirst("X-Service-Auth"))
                    && "1".equals(ex.getRequestHeaders().getFirst("X-User-Id"));
            ex.sendResponseHeaders(ok ? 200 : 401, -1);
            ex.close();
        });
        server.createContext("/api/v1/internal/ownership/agents/planner", ex -> {
            boolean ok = "svc-secret".equals(ex.getRequestHeaders().getFirst("X-Service-Auth"))
                    && "1".equals(ex.getRequestHeaders().getFirst("X-User-Id"));
            ex.sendResponseHeaders(ok ? 200 : 401, -1);
            ex.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OrchestratorScopeOwnershipClient client = new OrchestratorScopeOwnershipClient(baseUrl, 1500, "svc-secret");

            assertTrue(client.ownsWorkflow(1L, 10L, "tok"));
            assertFalse(client.ownsWorkflow(1L, 99L, "tok"));
            assertTrue(client.ownsExecution(1L, 500L, 10L, "tok"));
            assertTrue(client.ownsExecution(1L, 500L, null, "tok"));
            assertTrue(client.ownsAgent(1L, "planner", true, "tok"));
            assertTrue(client.ownsAgent(1L, "retired", false, "tok"));
            assertFalse(client.ownsAgent(1L, "retired", true, "tok"));

            // Background caller without user Bearer JWT uses X-Service-Auth + X-User-Id
            assertTrue(client.ownsExecution(1L, 500L, 10L, null));
            assertTrue(client.ownsAgent(1L, "planner", true, null));

            // Without bearer token OR service auth token, client fails closed
            OrchestratorScopeOwnershipClient noSvcAuth = new OrchestratorScopeOwnershipClient(baseUrl, 1500, "");
            assertFalse(noSvcAuth.ownsExecution(1L, 500L, 10L, null));
            assertFalse(noSvcAuth.ownsAgent(1L, "planner", true, null));
        } finally {
            server.stop(0);
        }

        assertThrows(IllegalArgumentException.class,
                () -> new OrchestratorScopeOwnershipClient("file:///tmp", 500));
    }

    @Test
    void authFilterEnforcesInternalServiceAuthJwtAnd503OnRevocationOutage() throws Exception {
        MemoryJwtService jwtService = mock(MemoryJwtService.class);
        MemoryAuthFilter filter = new MemoryAuthFilter(jwtService, "expected-secret");

        // Internal endpoint rejects missing or wrong token
        MockHttpServletRequest badInternal = new MockHttpServletRequest("POST", "/api/v1/memory/internal/snapshots");
        MockHttpServletResponse badResp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(badInternal, badResp, chain);
        assertEquals(401, badResp.getStatus());
        verifyNoInteractions(chain);

        // Internal endpoint with valid token passes
        MockHttpServletRequest goodInternal = new MockHttpServletRequest("POST", "/api/v1/memory/internal/snapshots");
        goodInternal.addHeader("X-Service-Auth", "expected-secret");
        MockHttpServletResponse goodResp = new MockHttpServletResponse();
        filter.doFilter(goodInternal, goodResp, chain);
        verify(chain).doFilter(goodInternal, goodResp);

        // Internal entries PUT endpoint also enforces X-Service-Auth
        MockHttpServletRequest badInternalPut = new MockHttpServletRequest("PUT", "/api/v1/memory/internal/entries");
        MockHttpServletResponse badPutResp = new MockHttpServletResponse();
        FilterChain putChain = mock(FilterChain.class);
        filter.doFilter(badInternalPut, badPutResp, putChain);
        assertEquals(401, badPutResp.getStatus());
        verifyNoInteractions(putChain);

        MockHttpServletRequest goodInternalPut = new MockHttpServletRequest("PUT", "/api/v1/memory/internal/entries");
        goodInternalPut.addHeader("X-Service-Auth", "expected-secret");
        MockHttpServletResponse goodPutResp = new MockHttpServletResponse();
        filter.doFilter(goodInternalPut, goodPutResp, putChain);
        verify(putChain).doFilter(goodInternalPut, goodPutResp);

        // Blank configured service token always fails closed
        MemoryAuthFilter unconfiguredFilter = new MemoryAuthFilter(jwtService, "");
        MockHttpServletResponse unconfResp = new MockHttpServletResponse();
        unconfiguredFilter.doFilter(goodInternal, unconfResp, mock(FilterChain.class));
        assertEquals(401, unconfResp.getStatus());

        // Revocation outage -> 503
        when(jwtService.parseAndValidateToken("tok-503"))
                .thenThrow(new MemoryJwtService.RevocationUnavailableException("Redis down"));
        MockHttpServletRequest userReq = new MockHttpServletRequest("GET", "/api/v1/memory");
        userReq.addHeader("Authorization", "Bearer tok-503");
        MockHttpServletResponse userResp = new MockHttpServletResponse();
        filter.doFilter(userReq, userResp, mock(FilterChain.class));
        assertEquals(503, userResp.getStatus());
        assertNull(MemoryUserContext.getUserId());

        // Valid JWT sets and clears MemoryUserContext
        Claims claims = mock(Claims.class);
        when(claims.get("userId")).thenReturn(55L);
        when(jwtService.parseAndValidateToken("tok-ok")).thenReturn(claims);
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/api/v1/memory");
        okReq.addHeader("Authorization", "Bearer tok-ok");
        AtomicReference<Long> seenUser = new AtomicReference<>();
        filter.doFilter(okReq, new MockHttpServletResponse(), (req, res) -> seenUser.set(MemoryUserContext.getUserId()));
        assertEquals(55L, seenUser.get());
        assertNull(MemoryUserContext.getUserId());
    }

    private static byte[] unsignedBytes(byte[] raw) {
        if (raw.length > 1 && raw[0] == 0) {
            byte[] trimmed = new byte[raw.length - 1];
            System.arraycopy(raw, 1, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return raw;
    }
}
