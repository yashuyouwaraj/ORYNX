package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Step36OrchestratorJwtHardeningTest {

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

    private static OrchestratorJwksKeyResolver newResolver() {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        return new OrchestratorJwksKeyResolver(null, "localhost", 300, 10, pubPem, "orynx-key-1", null);
    }

    private final OrchestratorJwtService jwtService = new OrchestratorJwtService(newResolver(), null);

    @Test
    void acceptsValidHardenedRs256AdminToken() {
        String token = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();

        OrchestratorJwtService.AdminPrincipal principal = jwtService.requireAdminPrincipal("Bearer " + token);
        assertThat(principal.userId()).isEqualTo(10L);
        assertThat(principal.email()).isEqualTo("admin@orynx.local");
    }

    @Test
    void rejectsMissingExpWrongIssWrongAudAlgNoneAndHs256Downgrade() {
        // Missing exp
        String noExp = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> jwtService.parseAndValidateToken(noExp))
                .isInstanceOf(MissingClaimException.class);
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + noExp))
                .isInstanceOf(UnauthorizedException.class);

        // Wrong issuer
        String wrongIss = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("forged")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + wrongIss))
                .isInstanceOf(UnauthorizedException.class);

        // Wrong audience
        String wrongAud = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("other-app")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + wrongAud))
                .isInstanceOf(UnauthorizedException.class);

        // alg=none
        String hdr = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin@orynx.local\",\"userId\":10,\"role\":\"ADMIN\",\"exp\":4102444800}"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + hdr + "." + body + "."))
                .isInstanceOf(UnauthorizedException.class);

        // HS256 downgrade
        String hs256 = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> jwtService.parseAndValidateToken(hs256))
                .isInstanceOf(UnsupportedJwtException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesRedisRevocationAndFailsClosedOnRedisOutage() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        OrchestratorRedisRevocationService revSvc = new OrchestratorRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );
        OrchestratorJwtService revJwtService = new OrchestratorJwtService(newResolver(), revSvc);

        String adminTok = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();

        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        assertThatThrownBy(() -> revJwtService.requireAdminPrincipal("Bearer " + adminTok))
                .isInstanceOf(UnauthorizedException.class);

        when(redisTemplate.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));
        assertThatThrownBy(() -> revJwtService.requireAdminPrincipal("Bearer " + adminTok))
                .isInstanceOf(OrchestratorJwtService.RevocationUnavailableException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void auditS39Aud03_activeWebSocketSessionTerminatedWhenTokenRevoked() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        OrchestratorRedisRevocationService revSvc = new OrchestratorRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );

        WebSocketSessionRegistry registry = new WebSocketSessionRegistry();
        WebSocketPrincipal principal = new WebSocketPrincipal(
                10L, "alice@orynx.io", java.time.Instant.now().plusSeconds(600),
                "ws-jti-1", java.time.Instant.now().minusSeconds(5)
        );
        registry.registerPrincipal("sess-1", principal);

        WebSocketOutboundAuthChannelInterceptor outbound =
                new WebSocketOutboundAuthChannelInterceptor(registry, revSvc);

        var accessor = org.springframework.messaging.simp.stomp.StompHeaderAccessor.create(
                org.springframework.messaging.simp.stomp.StompCommand.MESSAGE);
        accessor.setSessionId("sess-1");
        accessor.setDestination("/user/queue/workflows");
        var msg = org.springframework.messaging.support.MessageBuilder.createMessage(
                "payload", accessor.getMessageHeaders());

        // Not revoked -> delivered
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
        assertThat(outbound.preSend(msg, mock(org.springframework.messaging.MessageChannel.class))).isNotNull();

        // Revoked -> suppressed and session terminated
        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        assertThat(outbound.preSend(msg, mock(org.springframework.messaging.MessageChannel.class))).isNull();
        assertThat(registry.getPrincipal("sess-1")).isNull();
    }
}
