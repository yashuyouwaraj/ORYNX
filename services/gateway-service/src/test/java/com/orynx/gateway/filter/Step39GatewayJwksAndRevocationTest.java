package com.orynx.gateway.filter;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Step39GatewayJwksAndRevocationTest {

    private static KeyPair generateRsa() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        return kpg.generateKeyPair();
    }

    private static String b64u(BigInteger val) {
        byte[] bytes = val.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] stripped = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, stripped, 0, stripped.length);
            bytes = stripped;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Test
    void jwksResolver_fetchesKeys_throttlesUnknownKidAbuse_andRejectsSsrfHosts() throws Exception {
        assertThatThrownBy(() -> new GatewayJwksKeyResolver(
                "http://169.254.169.254/latest/meta-data",
                "auth-service,localhost,127.0.0.1",
                300, 10, null, null, null
        )).isInstanceOf(IllegalStateException.class);

        KeyPair kp1 = generateRsa();
        KeyPair kp2 = generateRsa();
        RSAPublicKey pub1 = (RSAPublicKey) kp1.getPublic();
        RSAPublicKey pub2 = (RSAPublicKey) kp2.getPublic();

        AtomicInteger fetchCount = new AtomicInteger(0);
        AtomicReference<String> jwksPayload = new AtomicReference<>(String.format(
                "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\"k1\",\"n\":\"%s\",\"e\":\"%s\"}]}",
                b64u(pub1.getModulus()), b64u(pub1.getPublicExponent())
        ));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/jwks.json", exchange -> {
            fetchCount.incrementAndGet();
            byte[] body = jwksPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        try {
            String uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/.well-known/jwks.json";
            GatewayJwksKeyResolver resolver = new GatewayJwksKeyResolver(
                    uri, "127.0.0.1", 300, 60, null, null, null
            );

            assertThat(resolver.resolveKey("k1")).isNotNull();
            assertThat(fetchCount.get()).isEqualTo(1);

            // Unknown kid spam must be throttled (still only 1 HTTP fetch)
            for (int i = 0; i < 10; i++) {
                assertThat(resolver.resolveKey("unknown-" + i)).isNull();
            }
            assertThat(fetchCount.get()).isEqualTo(1);

            // With short cooldown, rotation to k2 is discovered
            GatewayJwksKeyResolver fastResolver = new GatewayJwksKeyResolver(
                    uri, "127.0.0.1", 300, 1, null, null, null
            );
            assertThat(fastResolver.resolveKey("k1")).isNotNull();
            jwksPayload.set(String.format(
                    "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\"k1\",\"n\":\"%s\",\"e\":\"%s\"}," +
                    "{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\"k2\",\"n\":\"%s\",\"e\":\"%s\"}]}",
                    b64u(pub1.getModulus()), b64u(pub1.getPublicExponent()),
                    b64u(pub2.getModulus()), b64u(pub2.getPublicExponent())
            ));
            Thread.sleep(1100L);
            assertThat(fastResolver.resolveKey("k2")).isNotNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void filter_enforcesRedisRevocation_andFailsClosedOnRedisOutage() throws Exception {
        KeyPair kp = generateRsa();
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        GatewayJwksKeyResolver resolver = new GatewayJwksKeyResolver(
                null, "localhost", 300, 10, pubPem, "k1", null
        );

        ReactiveStringRedisTemplate redisTemplate = mock(ReactiveStringRedisTemplate.class);
        ReactiveValueOperations<String, String> valueOps = mock(ReactiveValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        GatewayRedisRevocationService revSvc = new GatewayRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:", 1500
        );
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(resolver, revSvc);
        GatewayFilterChain chain = ex -> Mono.empty();

        String jti = UUID.randomUUID().toString();
        String jwt = Jwts.builder()
                .setHeaderParam("kid", "k1")
                .setId(jti)
                .setSubject("alice@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(kp.getPrivate(), SignatureAlgorithm.RS256)
                .compact();

        // 1. Revoked jti -> 401
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(true));
        when(valueOps.get(anyString())).thenReturn(Mono.empty());
        MockServerWebExchange revokedEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
        );
        filter.filter(revokedEx, chain).block();
        assertThat(revokedEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 2. Redis outage -> 503 Service Unavailable (fail-closed)
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.error(new RedisConnectionFailureException("Redis down")));
        MockServerWebExchange outageEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
        );
        filter.filter(outageEx, chain).block();
        assertThat(outageEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // 3. HS256 downgrade attempt -> 401
        String hs256 = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject("alice@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockServerWebExchange hsEx = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/workflows").header(HttpHeaders.AUTHORIZATION, "Bearer " + hs256)
        );
        filter.filter(hsEx, chain).block();
        assertThat(hsEx.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 4. S39-AUD-02: Client-supplied X-Service-Auth is stripped before forwarding downstream
        when(redisTemplate.hasKey(anyString())).thenReturn(Mono.just(false));
        AtomicReference<org.springframework.web.server.ServerWebExchange> forwarded = new AtomicReference<>();
        GatewayFilterChain captureChain = ex -> {
            forwarded.set(ex);
            return Mono.empty();
        };
        MockServerWebExchange spoofSvcEx = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v1/plans")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                        .header("X-Service-Auth", "spoofed-internal-secret")
                        .header("X-Role", "ADMIN")
        );
        filter.filter(spoofSvcEx, captureChain).block();
        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst("X-Service-Auth")).isNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst("X-Role")).isNull();

        // 5. S39-AUD-06: Empty jwksAllowedHosts fails closed when jwksUri is configured
        assertThatThrownBy(() -> new GatewayJwksKeyResolver(
                "http://auth-service:8081/.well-known/jwks.json",
                "",
                300, 10, null, null, null
        )).isInstanceOf(IllegalStateException.class);
    }
}
