package com.orynx.realtime.security;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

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

class RealtimeSecurityClientsTest {

    @Test
    void orchestratorOwnershipClientVerifiesHttp200AndFailsClosedOnNon200OrOutage() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/workflows/10", exchange -> {
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/api/v1/workflows/20", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.createContext("/api/v1/workflows/30", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.createContext("/api/v1/workflows/40", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            OrchestratorWorkflowOwnershipClient client = new OrchestratorWorkflowOwnershipClient(baseUrl, 1500);

            assertTrue(client.ownsWorkflow(10L, 42L, "jwt-token-abc"));
            assertEquals("Bearer jwt-token-abc", receivedAuth.get());

            assertFalse(client.ownsWorkflow(20L, 42L, "jwt-token-abc"));
            assertFalse(client.ownsWorkflow(30L, 42L, "jwt-token-abc"));
            assertFalse(client.ownsWorkflow(40L, 42L, "jwt-token-abc"));
            assertFalse(client.ownsWorkflow(null, 42L, "jwt-token-abc"));
            assertFalse(client.ownsWorkflow(10L, 42L, " "));
        } finally {
            server.stop(0);
        }

        // Unreachable server fails closed
        OrchestratorWorkflowOwnershipClient deadClient = new OrchestratorWorkflowOwnershipClient("http://127.0.0.1:1", 300);
        assertFalse(deadClient.ownsWorkflow(10L, 42L, "jwt-token-abc"));

        // Non-http(s) scheme rejected at construction
        assertThrows(IllegalArgumentException.class,
                () -> new OrchestratorWorkflowOwnershipClient("file:///etc/passwd", 500));
    }

    @Test
    void jwksResolverFetchesRsaKeyOverHttpValidatesJwtAndRejectsDisallowedHost() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        RSAPrivateKey privateKey = (RSAPrivateKey) kp.getPrivate();
        RSAPublicKey publicKey = (RSAPublicKey) kp.getPublic();

        String n = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(publicKey.getModulus().toByteArray()));
        String e = Base64.getUrlEncoder().withoutPadding().encodeToString(unsignedBytes(publicKey.getPublicExponent().toByteArray()));
        String jwksJson = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"live-k1\",\"n\":\"" + n + "\",\"e\":\"" + e + "\"}]}";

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
            RealtimeJwksKeyResolver resolver = new RealtimeJwksKeyResolver(
                    jwksUrl, "127.0.0.1,localhost", 300, 1, null, null, null
            );
            RealtimeJwtService jwtService = new RealtimeJwtService(resolver, null);

            String jwt = Jwts.builder()
                    .setHeaderParam("kid", "live-k1")
                    .setSubject("alice@orynx.test")
                    .setIssuer("orynx-auth")
                    .setAudience("orynx-platform")
                    .setId("jti-live")
                    .claim("userId", 88L)
                    .setIssuedAt(Date.from(Instant.now().minusSeconds(5)))
                    .setExpiration(Date.from(Instant.now().plusSeconds(300)))
                    .signWith(privateKey, SignatureAlgorithm.RS256)
                    .compact();

            Claims claims = jwtService.parseAndValidateToken(jwt);
            assertEquals(88L, RealtimeJwtService.extractUserId(claims));
            assertEquals("alice@orynx.test", claims.getSubject());
        } finally {
            server.stop(0);
        }

        // SSRF protection: disallowed JWKS host rejected
        assertThrows(IllegalArgumentException.class, () -> new RealtimeJwksKeyResolver(
                "http://169.254.169.254/latest/meta-data", "auth-service,localhost", 300, 10, null, null, null
        ));
    }

    @Test
    void redisRevocationServiceChecksJtiUserValidAfterAndFailClosedPolicy() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        RealtimeRedisRevocationService failClosedSvc = new RealtimeRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );

        String jtiKey = "orynx:auth:revoked:jti:" + RealtimeRedisRevocationService.sha256Hex("jti-1");
        when(redisTemplate.hasKey(jtiKey)).thenReturn(false);
        when(valueOps.get("orynx:auth:revoked:user:5:valid_after")).thenReturn(null);
        assertEquals(RealtimeRedisRevocationService.Status.VALID,
                failClosedSvc.checkRevocation("jti-1", 5L, Instant.now()));

        // Revoked by JTI
        when(redisTemplate.hasKey(jtiKey)).thenReturn(true);
        assertEquals(RealtimeRedisRevocationService.Status.REVOKED,
                failClosedSvc.checkRevocation("jti-1", 5L, Instant.now()));

        // Revoked by user valid_after
        when(redisTemplate.hasKey(jtiKey)).thenReturn(false);
        long cutoff = Instant.now().toEpochMilli();
        when(valueOps.get("orynx:auth:revoked:user:5:valid_after")).thenReturn(String.valueOf(cutoff));
        assertEquals(RealtimeRedisRevocationService.Status.REVOKED,
                failClosedSvc.checkRevocation("jti-1", 5L, Instant.ofEpochMilli(cutoff - 1000)));
        assertEquals(RealtimeRedisRevocationService.Status.VALID,
                failClosedSvc.checkRevocation("jti-1", 5L, Instant.ofEpochMilli(cutoff + 1000)));

        // Redis outage -> fail-closed returns INFRA_UNAVAILABLE
        when(redisTemplate.hasKey(anyString())).thenThrow(new RuntimeException("Redis unreachable"));
        assertEquals(RealtimeRedisRevocationService.Status.INFRA_UNAVAILABLE,
                failClosedSvc.checkRevocation("jti-1", 5L, Instant.now()));

        // Fail-open returns VALID when configured
        RealtimeRedisRevocationService failOpenSvc = new RealtimeRedisRevocationService(
                redisTemplate, null, true, false, "orynx:auth:revoked:"
        );
        assertEquals(RealtimeRedisRevocationService.Status.VALID,
                failOpenSvc.checkRevocation("jti-1", 5L, Instant.now()));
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
