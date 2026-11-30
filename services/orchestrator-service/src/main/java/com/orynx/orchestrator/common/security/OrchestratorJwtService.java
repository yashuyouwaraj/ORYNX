package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.outbox.OutboxAdminForbiddenException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.SigningKeyResolverAdapter;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.Locale;

@Service
public class OrchestratorJwtService {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;

    public static class RevocationUnavailableException extends RuntimeException {
        public RevocationUnavailableException(String message) {
            super(message);
        }
    }

    private final OrchestratorJwksKeyResolver jwksKeyResolver;
    private final OrchestratorRedisRevocationService revocationService;
    private final MeterRegistry meterRegistry;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long clockSkewSeconds;
    private final boolean legacyHs256Enabled;
    private final String legacySecret;

    @Autowired
    public OrchestratorJwtService(
            @Value("${orynx.jwt.jwks-uri:http://localhost:8081/.well-known/jwks.json}") String jwksUri,
            @Value("${orynx.jwt.jwks-allowed-hosts:auth-service,localhost,127.0.0.1}") String jwksAllowedHosts,
            @Value("${orynx.jwt.jwks-cache-ttl-seconds:300}") long jwksCacheTtlSeconds,
            @Value("${orynx.jwt.jwks-min-refresh-interval-seconds:10}") long jwksMinRefreshIntervalSeconds,
            @Value("${orynx.jwt.public-key-pem:}") String staticPublicKeyPem,
            @Value("${orynx.jwt.public-key-kid:orynx-key-1}") String staticKid,
            @Value("${orynx.jwt.issuer:orynx-auth}") String expectedIssuer,
            @Value("${orynx.jwt.audience:orynx-platform}") String expectedAudience,
            @Value("${orynx.jwt.clock-skew-seconds:0}") long clockSkewSeconds,
            @Value("${orynx.jwt.legacy-hs256.enabled:false}") boolean legacyHs256Enabled,
            @Value("${jwt.secret:}") String legacySecret,
            @Autowired(required = false) OrchestratorRedisRevocationService revocationService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.jwksKeyResolver = new OrchestratorJwksKeyResolver(
                jwksUri,
                jwksAllowedHosts,
                jwksCacheTtlSeconds,
                jwksMinRefreshIntervalSeconds,
                staticPublicKeyPem,
                staticKid,
                meterRegistry
        );
        this.revocationService = revocationService;
        this.meterRegistry = meterRegistry;
        this.expectedIssuer = expectedIssuer;
        this.expectedAudience = expectedAudience;
        this.clockSkewSeconds = clockSkewSeconds;
        this.legacyHs256Enabled = legacyHs256Enabled;
        this.legacySecret = legacySecret;
    }

    public OrchestratorJwtService(
            OrchestratorJwksKeyResolver jwksKeyResolver,
            OrchestratorRedisRevocationService revocationService
    ) {
        this.jwksKeyResolver = jwksKeyResolver;
        this.revocationService = revocationService;
        this.meterRegistry = null;
        this.expectedIssuer = "orynx-auth";
        this.expectedAudience = "orynx-platform";
        this.clockSkewSeconds = 0L;
        this.legacyHs256Enabled = false;
        this.legacySecret = "";
    }

    public Claims parseAndValidateToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            recordFailure("malformed");
            throw new IllegalArgumentException("Token must not be blank");
        }
        if (jwksKeyResolver == null && (!legacyHs256Enabled || legacySecret == null
                || legacySecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH)) {
            throw new IllegalStateException("JWT verification keys are not configured securely");
        }

        long skew = Math.max(0L, clockSkewSeconds);
        String resolvedIssuer = (expectedIssuer != null && !expectedIssuer.isBlank()) ? expectedIssuer.trim() : "orynx-auth";
        String resolvedAudience = (expectedAudience != null && !expectedAudience.isBlank()) ? expectedAudience.trim() : "orynx-platform";

        try {
            Jws<Claims> jws = Jwts.parserBuilder()
                    .setAllowedClockSkewSeconds(skew)
                    .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                        @Override
                        public Key resolveSigningKey(JwsHeader header, Claims claims) {
                            String alg = header != null ? header.getAlgorithm() : null;
                            if (SignatureAlgorithm.RS256.getValue().equals(alg)) {
                                String kid = header.getKeyId();
                                if (kid == null || kid.isBlank()) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("JWT missing required kid header");
                                }
                                RSAPublicKey pub = jwksKeyResolver != null ? jwksKeyResolver.resolveKey(kid) : null;
                                if (pub == null) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("Unknown JWT kid: " + kid);
                                }
                                return pub;
                            }
                            if (SignatureAlgorithm.HS256.getValue().equals(alg) && legacyHs256Enabled
                                    && legacySecret != null && legacySecret.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTE_LENGTH) {
                                return Keys.hmacShaKeyFor(legacySecret.getBytes(StandardCharsets.UTF_8));
                            }
                            recordFailure("unsupported_alg");
                            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
                        }
                    })
                    .build()
                    .parseClaimsJws(token.trim());

            Claims claims = jws.getBody();
            if (claims.getExpiration() == null) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT expiration claim");
            }
            if (claims.getIssuedAt() == null) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT issued-at claim");
            }
            if (claims.getIssuedAt().toInstant().isAfter(Instant.now().plusSeconds(skew))) {
                recordFailure("malformed");
                throw new IncorrectClaimException(jws.getHeader(), claims, "JWT issued-at is in the future");
            }
            if (claims.getSubject() == null || claims.getSubject().isBlank()) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT subject claim");
            }
            if (claims.getId() == null || claims.getId().isBlank()) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT jti claim");
            }
            if (!resolvedIssuer.equals(claims.getIssuer())) {
                recordFailure("invalid_issuer");
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
            }
            if (!resolvedAudience.equals(claims.getAudience())) {
                recordFailure("invalid_audience");
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
            }

            if (revocationService != null) {
                Long userId = extractUserIdFromClaims(claims);
                Date iatDate = claims.getIssuedAt();
                Instant iat = iatDate != null ? iatDate.toInstant() : null;
                OrchestratorRedisRevocationService.Status status =
                        revocationService.checkRevocation(claims.getId(), userId, iat);
                if (status == OrchestratorRedisRevocationService.Status.REVOKED) {
                    recordFailure("revoked");
                    throw new JwtException("Token has been revoked");
                }
                if (status == OrchestratorRedisRevocationService.Status.INFRA_UNAVAILABLE) {
                    throw new RevocationUnavailableException("Token revocation service temporarily unavailable");
                }
            }

            return claims;
        } catch (ExpiredJwtException ex) {
            recordFailure("expired");
            throw ex;
        } catch (SignatureException ex) {
            recordFailure("invalid_signature");
            throw ex;
        } catch (MalformedJwtException ex) {
            recordFailure("malformed");
            throw ex;
        }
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
     * Step 34/39: Verifies Bearer JWT RS256 signature, expiration, revocation, required userId, and ADMIN role.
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
        } catch (RevocationUnavailableException ex) {
            throw ex;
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

    private void recordFailure(String reason) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.validation.failures")
                    .tag("service", "orchestrator-service")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    public record AdminPrincipal(Long userId, String email, String operatorId) {}
}
