package com.orynx.execution.outbox;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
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

class Step36ExecutionJwtHardeningTest {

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

    private static ExecutionJwksKeyResolver newResolver() {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        return new ExecutionJwksKeyResolver(null, "localhost", 300, 10, pubPem, "orynx-key-1", null);
    }

    private final ExecutionAdminJwtVerifier verifier = new ExecutionAdminJwtVerifier(newResolver(), null);

    @Test
    void acceptsValidHardenedRs256AdminToken() {
        String token = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();

        ExecutionAdminJwtVerifier.AdminPrincipal principal = verifier.requireAdminPrincipal("Bearer " + token);
        assertThat(principal.userId()).isEqualTo(20L);
        assertThat(principal.email()).isEqualTo("admin@orynx.local");
    }

    @Test
    void rejectsMissingExpWrongIssWrongAudAlgNoneHs256DowngradeAndUserRole() {
        // Missing exp -> 401
        String noExp = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + noExp))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // Wrong issuer -> 401
        String wrongIss = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("evil")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + wrongIss))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // Wrong audience -> 401
        String wrongAud = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("other")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + wrongAud))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // alg=none -> 401
        String hdr = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin@orynx.local\",\"userId\":20,\"role\":\"ADMIN\",\"exp\":4102444800}"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + hdr + "." + body + "."))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // HS256 downgrade -> 401
        String hs256 = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + hs256))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // USER role -> 403
        String userToken = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("user@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 21L)
                .claim("role", "USER")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + userToken))
                .isInstanceOf(ExecutionOutboxAdminExceptions.ForbiddenException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesRedisRevocationAndFailsClosedOnRedisOutage() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        ExecutionRedisRevocationService revSvc = new ExecutionRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );
        ExecutionAdminJwtVerifier revVerifier = new ExecutionAdminJwtVerifier(newResolver(), revSvc);

        String adminTok = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();

        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        assertThatThrownBy(() -> revVerifier.requireAdminPrincipal("Bearer " + adminTok))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        when(redisTemplate.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));
        assertThatThrownBy(() -> revVerifier.requireAdminPrincipal("Bearer " + adminTok))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);
    }
}
