package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.outbox.OutboxAdminForbiddenException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.util.Collection;
import java.util.Locale;

@Service
public class OrchestratorJwtService {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;

    @Value("${jwt.secret:}")
    private String secret;

    public OrchestratorJwtService() {}

    public OrchestratorJwtService(String secret) {
        this.secret = secret;
    }

    public Claims parseAndValidateToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            throw new IllegalArgumentException("Token must not be blank");
        }
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH) {
            throw new IllegalStateException("JWT secret is not configured securely");
        }
        Key key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        Jws<Claims> jws = Jwts.parserBuilder()
                .setSigningKey(key)
                .build()
                .parseClaimsJws(token);
        String alg = jws.getHeader() != null ? jws.getHeader().getAlgorithm() : null;
        if (!SignatureAlgorithm.HS256.getValue().equals(alg)) {
            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
        }
        Claims claims = jws.getBody();
        if (claims.getExpiration() == null) {
            throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT expiration claim");
        }
        if (claims.getIssuer() != null && !"orynx-auth".equals(claims.getIssuer())) {
            throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
        }
        if (claims.getAudience() != null && !"orynx-platform".equals(claims.getAudience())) {
            throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
        }
        return claims;
    }

    public Long extractUserId(String token) {
        Claims claims = parseAndValidateToken(token);
        return extractUserIdFromClaims(claims);
    }

    public String extractEmail(String token) {
        Claims claims = parseAndValidateToken(token);
        return claims.getSubject();
    }

    /**
     * Step 34: Verifies Bearer JWT signature, expiration, required userId, and ADMIN role.
     * Never trusts X-User-Id or X-Role headers.
     */
    public AdminPrincipal requireAdminPrincipal(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new UnauthorizedException("Missing or invalid Authorization header");
        }
        String token = authorizationHeader.substring(7).trim();
        if (token.isEmpty()) {
            throw new UnauthorizedException("Bearer token is empty");
        }
        Claims claims;
        try {
            claims = parseAndValidateToken(token);
        } catch (JwtException | IllegalArgumentException | IllegalStateException ex) {
            throw new UnauthorizedException("Invalid or expired JWT token");
        }
        Long userId = extractUserIdFromClaims(claims);
        if (userId == null) {
            throw new UnauthorizedException("Token missing required userId claim");
        }
        if (!hasAdminRole(claims)) {
            throw new OutboxAdminForbiddenException("ADMIN role is required to access outbox administration endpoints");
        }
        String rawEmail = claims.getSubject();
        String safeEmail = rawEmail != null ? rawEmail.replace('\r', ' ').replace('\n', ' ').trim() : null;
        String operatorId = (safeEmail != null && !safeEmail.isBlank())
                ? "admin:" + userId + ":" + safeEmail
                : "admin:" + userId;
        if (operatorId.length() > 128) {
            operatorId = operatorId.substring(0, 128);
        }
        return new AdminPrincipal(userId, safeEmail, operatorId);
    }

    public static boolean hasAdminRole(Claims claims) {
        if (claims == null) {
            return false;
        }
        Object roleClaim = claims.get("role");
        if (roleClaim instanceof String s && isAdminRoleToken(s)) {
            return true;
        }
        Object rolesClaim = claims.get("roles");
        if (rolesClaim instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof String s && isAdminRoleToken(s)) {
                    return true;
                }
            }
        } else if (rolesClaim instanceof String s) {
            for (String part : s.split(",")) {
                if (isAdminRoleToken(part)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAdminRoleToken(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        return "ADMIN".equals(normalized) || "ROLE_ADMIN".equals(normalized);
    }

    private static Long extractUserIdFromClaims(Claims claims) {
        Object userId = claims.get("userId");
        if (userId instanceof Number number) {
            return number.longValue();
        } else if (userId != null) {
            try {
                return Long.parseLong(userId.toString());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public record AdminPrincipal(Long userId, String email, String operatorId) {}
}
