package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Step36OrchestratorJwtHardeningTest {

    private static final String SECRET = "step36-orchestrator-jwt-hardening-secret-32-bytes!!";
    private final OrchestratorJwtService jwtService = new OrchestratorJwtService(SECRET);

    @Test
    void acceptsValidHardenedHs256AdminToken() {
        String token = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();

        OrchestratorJwtService.AdminPrincipal principal = jwtService.requireAdminPrincipal("Bearer " + token);
        assertThat(principal.userId()).isEqualTo(10L);
        assertThat(principal.email()).isEqualTo("admin@orynx.local");
    }

    @Test
    void rejectsMissingExpWrongIssWrongAudAndAlgNone() {
        // Missing exp
        String noExp = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> jwtService.parseAndValidateToken(noExp))
                .isInstanceOf(MissingClaimException.class);
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + noExp))
                .isInstanceOf(UnauthorizedException.class);

        // Wrong issuer
        String wrongIss = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("forged")
                .setAudience("orynx-platform")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> jwtService.requireAdminPrincipal("Bearer " + wrongIss))
                .isInstanceOf(UnauthorizedException.class);

        // Wrong audience
        String wrongAud = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("other-app")
                .claim("userId", 10L)
                .claim("role", "ADMIN")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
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
    }
}
