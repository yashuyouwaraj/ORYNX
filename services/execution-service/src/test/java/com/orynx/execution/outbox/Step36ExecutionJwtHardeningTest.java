package com.orynx.execution.outbox;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Step36ExecutionJwtHardeningTest {

    private static final String SECRET = "step36-execution-jwt-hardening-secret-32-bytes!!!";
    private final ExecutionAdminJwtVerifier verifier = new ExecutionAdminJwtVerifier(SECRET);

    @Test
    void acceptsValidHardenedHs256AdminToken() {
        String token = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();

        ExecutionAdminJwtVerifier.AdminPrincipal principal = verifier.requireAdminPrincipal("Bearer " + token);
        assertThat(principal.userId()).isEqualTo(20L);
        assertThat(principal.email()).isEqualTo("admin@orynx.local");
    }

    @Test
    void rejectsMissingExpWrongIssWrongAudAlgNoneAndUserRole() {
        // Missing exp -> 401
        String noExp = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setIssuedAt(new Date())
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + noExp))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // Wrong issuer -> 401
        String wrongIss = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("evil")
                .setAudience("orynx-platform")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + wrongIss))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        // Wrong audience -> 401
        String wrongAud = Jwts.builder()
                .setSubject("admin@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("other")
                .claim("userId", 20L)
                .claim("role", "ADMIN")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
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

        // USER role -> 403
        String userToken = Jwts.builder()
                .setSubject("user@orynx.local")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 21L)
                .claim("role", "USER")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + userToken))
                .isInstanceOf(ExecutionOutboxAdminExceptions.ForbiddenException.class);
    }
}
