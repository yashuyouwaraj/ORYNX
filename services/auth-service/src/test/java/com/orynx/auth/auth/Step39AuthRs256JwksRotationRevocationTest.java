package com.orynx.auth.auth;

import com.orynx.auth.security.AuthRevokedTokenRepository;
import com.orynx.auth.security.AuthSecurityExceptions;
import com.orynx.auth.security.AuthSecurityProperties;
import com.orynx.auth.security.TokenRevocationService;
import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Step39AuthRs256JwksRotationRevocationTest {

    @Test
    void jwksEndpointPublishesPublicParametersOnlyAndSupportsKeyRotationAndRetirement() {
        KeyPair kp = AuthSigningKeyManager.generateRsaKeyPair();
        AuthSigningKeyManager km = new AuthSigningKeyManager("key-v1", (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
        AuthSecurityProperties props = new AuthSecurityProperties();
        JwtService jwtService = new JwtService(km, 3_600_000L, props);
        JwksController jwksController = new JwksController(km, props);

        String tokenV1 = jwtService.generateToken("alice@orynx.io", 10L, "USER");
        String headerJson = new String(Base64.getUrlDecoder().decode(tokenV1.split("\\.")[0]), StandardCharsets.UTF_8);
        assertThat(headerJson).contains("\"alg\":\"RS256\"").contains("\"kid\":\"key-v1\"");

        // Rotate to key-v2; both v1 and v2 are in JWKS and v1 tokens still verify
        String newKid = km.rotateSigningKey("key-v2");
        assertThat(newKid).isEqualTo("key-v2");

        ResponseEntity<Map<String, Object>> jwksResp = jwksController.jwks();
        assertThat(jwksResp.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> keys = (List<Map<String, Object>>) jwksResp.getBody().get("keys");
        assertThat(keys).hasSize(2);
        for (Map<String, Object> jwk : keys) {
            assertThat(jwk).containsEntry("kty", "RSA").containsEntry("alg", "RS256").containsEntry("use", "sig");
            assertThat(jwk).containsKeys("kid", "n", "e");
            assertThat(jwk).doesNotContainKeys("d", "p", "q", "dp", "dq", "qi");
        }

        assertThat(jwtService.parseAndValidateClaims(tokenV1).getSubject()).isEqualTo("alice@orynx.io");
        String tokenV2 = jwtService.generateToken("alice@orynx.io", 10L, "USER");
        assertThat(jwtService.parseAndValidateClaims(tokenV2).getSubject()).isEqualTo("alice@orynx.io");

        // Retire key-v1 -> v1 token is immediately rejected, v2 still passes
        km.retireVerificationKey("key-v1", false);
        assertThatThrownBy(() -> jwtService.parseAndValidateClaims(tokenV1))
                .isInstanceOf(UnsupportedJwtException.class);
        assertThat(jwtService.parseAndValidateClaims(tokenV2).getSubject()).isEqualTo("alice@orynx.io");

        // Emergency retire active key-v2 -> rotates to replacement key and removes key-v2
        String replacementKid = km.retireVerificationKey("key-v2", true);
        assertThat(replacementKid).isNotBlank().isNotEqualTo("key-v2");
        assertThatThrownBy(() -> jwtService.parseAndValidateClaims(tokenV2))
                .isInstanceOf(UnsupportedJwtException.class);
    }

    @Test
    void hs256DowngradeRejectedByDefault() {
        KeyPair kp = AuthSigningKeyManager.generateRsaKeyPair();
        AuthSigningKeyManager km = new AuthSigningKeyManager("key-v1", (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
        AuthSecurityProperties props = new AuthSecurityProperties();
        props.getJwt().setLegacyHs256Enabled(false);
        JwtService jwtService = new JwtService(km, 3_600_000L, props);

        String hs256Token = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject("attacker@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();

        assertThatThrownBy(() -> jwtService.parseAndValidateClaims(hs256Token))
                .isInstanceOf(UnsupportedJwtException.class);
    }

    @Test
    void tokenRevocationPropagatesToRedisWithBoundedTtlAndFailsClosedOnRedisError() {
        AuthRevokedTokenRepository revokedRepo = mock(AuthRevokedTokenRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        Instant fixedNow = Instant.parse("2026-11-30T12:00:00Z");
        Clock clock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        TokenRevocationService svc = new TokenRevocationService(revokedRepo, userRepo, null, clock, null);
        svc.setRedisTemplate(redisTemplate);
        AuthSecurityProperties props = new AuthSecurityProperties();
        props.getRevocation().setRedisEnabled(true);
        props.getRevocation().setRedisFailClosed(true);
        svc.setSecurityProperties(props);

        Instant exp = fixedNow.plusSeconds(1800);
        svc.revokeSingleToken("jti-abc-123", 42L, exp, "USER_LOGOUT");

        String expectedKey = "orynx:auth:revoked:jti:" + TokenRevocationService.sha256Hex("jti-abc-123");
        verify(valueOps).set(eq(expectedKey), eq("1"), eq(Duration.ofSeconds(1800)));

        // Verify user-wide revocation propagates valid_after
        User user = User.builder().id(42L).email("alice@orynx.io").role("USER").enabled(true).build();
        when(userRepo.findById(42L)).thenReturn(Optional.of(user));
        svc.revokeAllUserTokens(42L, "admin:1", "COMPROMISE");
        verify(valueOps).set(eq("orynx:auth:revoked:user:42:valid_after"), eq(Long.toString(fixedNow.toEpochMilli())), any(Duration.class));

        // Verify fail-closed on Redis write failure
        doThrow(new RedisConnectionFailureException("Redis down"))
                .when(valueOps).set(anyString(), anyString(), any(Duration.class));
        assertThatThrownBy(() -> svc.revokeSingleToken("jti-fail", 42L, exp, "USER_LOGOUT"))
                .isInstanceOf(AuthSecurityExceptions.AuthInfrastructureUnavailableException.class);
    }

    @Test
    void auditRemediations_userValidAfterTtlTracksJwtExpiration_reconcileWarmsRedis_andProdBlocksEphemeralKey() {
        // S39-AUD-05: Ephemeral dev key prohibited when production profile is active
        AuthSecurityProperties prodProps = new AuthSecurityProperties();
        prodProps.getJwt().setEphemeralDevKeyEnabled(true);
        assertThatThrownBy(() -> new AuthSigningKeyManager(prodProps, null, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prohibited when production profile is active");

        // S39-AUD-01: userValidAfter TTL scales with jwt.expiration when > default 3660s
        AuthRevokedTokenRepository revokedRepo = mock(AuthRevokedTokenRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        Instant fixedNow = Instant.parse("2026-11-30T12:00:00Z");
        TokenRevocationService svc = new TokenRevocationService(
                revokedRepo, userRepo, null, Clock.fixed(fixedNow, ZoneOffset.UTC), null);
        svc.setRedisTemplate(redisTemplate);
        svc.setSecurityProperties(new AuthSecurityProperties());
        svc.setJwtExpirationMs(86_400_000L); // 24 hours

        User user = User.builder().id(99L).email("bob@orynx.io").role("USER").enabled(true).build();
        when(userRepo.findById(99L)).thenReturn(Optional.of(user));
        svc.revokeAllUserTokens(99L, "admin:1", "LONG_TTL_CHECK");

        verify(valueOps).set(
                eq("orynx:auth:revoked:user:99:valid_after"),
                eq(Long.toString(fixedNow.toEpochMilli())),
                eq(Duration.ofSeconds(86_460L))
        );

        // S39-AUD-01: Reconciliation re-warms active revocations into Redis
        var activeRecord = com.orynx.auth.security.AuthRevokedToken.builder()
                .jti("jti-reconcile-1")
                .userId(99L)
                .revokedAt(fixedNow.minusSeconds(10))
                .expiresAt(fixedNow.plusSeconds(600))
                .reason("USER_LOGOUT")
                .build();
        when(revokedRepo.findByExpiresAtAfter(fixedNow)).thenReturn(List.of(activeRecord));
        int synced = svc.reconcileActiveRevocationsToRedis();
        assertThat(synced).isEqualTo(1);
        verify(valueOps).set(
                eq("orynx:auth:revoked:jti:" + TokenRevocationService.sha256Hex("jti-reconcile-1")),
                eq("1"),
                eq(Duration.ofSeconds(600))
        );
    }
}
