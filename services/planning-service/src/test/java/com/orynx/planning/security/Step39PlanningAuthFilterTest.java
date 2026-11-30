package com.orynx.planning.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Step39PlanningAuthFilterTest {

    private static KeyPair generateRsa() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        return kpg.generateKeyPair();
    }

    @Test
    @SuppressWarnings("unchecked")
    void planningAuthFilter_enforcesRs256Jwt_redisRevocation_andInternalServiceAuth() throws Exception {
        KeyPair kp = generateRsa();
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        PlanningJwksKeyResolver resolver = new PlanningJwksKeyResolver(
                null, "localhost", 300, 10, pubPem, "k1", null
        );

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        PlanningRedisRevocationService revSvc = new PlanningRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );
        PlanningAuthFilter filter = new PlanningAuthFilter(resolver, revSvc, "internal-svc-secret-token-at-least-32-bytes!!");

        // 1. Anonymous request to /api/v1/plans -> 401
        MockHttpServletResponse anonResp = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", "/api/v1/plans"), anonResp, new MockFilterChain());
        assertThat(anonResp.getStatus()).isEqualTo(401);

        // 2. Public /actuator/health -> 200
        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/actuator/health"), healthResp, new MockFilterChain());
        assertThat(healthResp.getStatus()).isEqualTo(200);

        // 3. Valid RS256 JWT (not revoked) -> 200
        String jwt = Jwts.builder()
                .setHeaderParam("kid", "k1")
                .setId(UUID.randomUUID().toString())
                .setSubject("alice@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 5L)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(kp.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
        when(valueOps.get(anyString())).thenReturn(null);

        MockHttpServletRequest validReq = new MockHttpServletRequest("POST", "/api/v1/plans");
        validReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + jwt);
        MockHttpServletResponse validResp = new MockHttpServletResponse();
        filter.doFilter(validReq, validResp, new MockFilterChain());
        assertThat(validResp.getStatus()).isEqualTo(200);

        // 4. Revoked JWT -> 401
        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        MockHttpServletResponse revokedResp = new MockHttpServletResponse();
        filter.doFilter(validReq, revokedResp, new MockFilterChain());
        assertThat(revokedResp.getStatus()).isEqualTo(401);

        // 5. Redis outage -> 503 fail-closed
        when(redisTemplate.hasKey(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));
        MockHttpServletResponse outageResp = new MockHttpServletResponse();
        filter.doFilter(validReq, outageResp, new MockFilterChain());
        assertThat(outageResp.getStatus()).isEqualTo(503);

        // 6. Valid X-Service-Auth (>= 32 bytes) -> 200; wrong X-Service-Auth -> 401
        MockHttpServletRequest svcOk = new MockHttpServletRequest("POST", "/api/v1/plans");
        svcOk.addHeader("X-Service-Auth", "internal-svc-secret-token-at-least-32-bytes!!");
        MockHttpServletResponse svcOkResp = new MockHttpServletResponse();
        filter.doFilter(svcOk, svcOkResp, new MockFilterChain());
        assertThat(svcOkResp.getStatus()).isEqualTo(200);

        // S39-AUD-04: Short (< 32 bytes) X-Service-Auth secret is rejected even if it matches
        PlanningAuthFilter shortSecretFilter = new PlanningAuthFilter(resolver, revSvc, "too-short");
        MockHttpServletRequest shortSvcReq = new MockHttpServletRequest("POST", "/api/v1/plans");
        shortSvcReq.addHeader("X-Service-Auth", "too-short");
        MockHttpServletResponse shortSvcResp = new MockHttpServletResponse();
        shortSecretFilter.doFilter(shortSvcReq, shortSvcResp, new MockFilterChain());
        assertThat(shortSvcResp.getStatus()).isEqualTo(401);

        MockHttpServletRequest svcBad = new MockHttpServletRequest("POST", "/api/v1/plans");
        svcBad.addHeader("X-Service-Auth", "wrong-secret");
        MockHttpServletResponse svcBadResp = new MockHttpServletResponse();
        filter.doFilter(svcBad, svcBadResp, new MockFilterChain());
        assertThat(svcBadResp.getStatus()).isEqualTo(401);

        // 7. HS256 downgrade -> 401
        String hs256 = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject("alice@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 5L)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        MockHttpServletRequest hsReq = new MockHttpServletRequest("POST", "/api/v1/plans");
        hsReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + hs256);
        MockHttpServletResponse hsResp = new MockHttpServletResponse();
        filter.doFilter(hsReq, hsResp, new MockFilterChain());
        assertThat(hsResp.getStatus()).isEqualTo(401);
    }
}
