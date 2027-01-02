package com.orynx.execution.outbox;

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
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.Locale;

/**
 * Step 34/39: RS256 + JWKS + Redis-revocation JWT verifier for execution-service
 * outbox administration endpoints.
 */
@Component
public class ExecutionAdminJwtVerifier {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;

    private final ExecutionJwksKeyResolver jwksKeyResolver;
    private final ExecutionRedisRevocationService revocationService;
    private final MeterRegistry meterRegistry;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long clockSkewSeconds;
    private final boolean legacyHs256Enabled;
    private final String legacySecret;

    @Autowired
    public ExecutionAdminJwtVerifier(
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
            @Autowired(required = false) ExecutionRedisRevocationService revocationService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.jwksKeyResolver = new ExecutionJwksKeyResolver(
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

    public ExecutionAdminJwtVerifier(
            ExecutionJwksKeyResolver jwksKeyResolver,
            ExecutionRedisRevocationService revocationService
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

    public AdminPrincipal requireAdminPrincipal(String authorizationHeader) {
        AdminPrincipal principal = requireAuthenticatedPrincipal(authorizationHeader);
        if (!principal.admin()) {
            throw new ExecutionOutboxAdminExceptions.ForbiddenException(
                    "ADMIN role is required to access execution outbox administration endpoints"
            );
        }
        return principal;
    }

    public AdminPrincipal requireAuthenticatedPrincipal(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Missing or invalid Authorization header");
        }
        String token = authorizationHeader.substring(7).trim();
        if (token.isEmpty()) {
            recordFailure("malformed");
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Bearer token is empty");
        }
        if (jwksKeyResolver == null && (!legacyHs256Enabled || legacySecret == null
                || legacySecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH)) {
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("JWT verification is not configured");
        }

        long skew = Math.max(0L, clockSkewSeconds);
        String resolvedIssuer = (expectedIssuer != null && !expectedIssuer.isBlank()) ? expectedIssuer.trim() : "orynx-auth";
        String resolvedAudience = (expectedAudience != null && !expectedAudience.isBlank()) ? expectedAudience.trim() : "orynx-platform";

        Claims claims;
        try {
            Jws<Claims> jws = Jwts.parserBuilder()
                    .setAllowedClockSkewSeconds(skew)
                    .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                        @Override
                        public Key resolveSigningKey(JwsHeader header, Claims c) {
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
                    .parseClaimsJws(token);

            claims = jws.getBody();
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
        } catch (ExpiredJwtException ex) {
            recordFailure("expired");
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Invalid or expired JWT token");
        } catch (SignatureException ex) {
            recordFailure("invalid_signature");
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Invalid or expired JWT token");
        } catch (MalformedJwtException ex) {
            recordFailure("malformed");
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Invalid or expired JWT token");
        } catch (JwtException | IllegalArgumentException ex) {
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Invalid or expired JWT token");
        }

        Long userId = extractUserId(claims);
        if (userId == null) {
            recordFailure("missing_claims");
            throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Token missing required userId claim");
        }

        if (revocationService != null) {
            Date iatDate = claims.getIssuedAt();
            Instant iat = iatDate != null ? iatDate.toInstant() : null;
            ExecutionRedisRevocationService.Status status =
                    revocationService.checkRevocation(claims.getId(), userId, iat);
            if (status == ExecutionRedisRevocationService.Status.REVOKED) {
                recordFailure("revoked");
                throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Token has been revoked");
            }
            if (status == ExecutionRedisRevocationService.Status.INFRA_UNAVAILABLE) {
                throw new ExecutionOutboxAdminExceptions.UnauthorizedException("Token revocation service temporarily unavailable");
            }
        }

        boolean isAdmin = hasAdminRole(claims);

        String rawEmail = claims.getSubject();
        String safeEmail = rawEmail != null ? rawEmail.replace('\r', ' ').replace('\n', ' ').trim() : null;
        String operatorId = (safeEmail != null && !safeEmail.isBlank())
                ? "admin:" + userId + ":" + safeEmail
                : "admin:" + userId;
        if (operatorId.length() > 128) {
            operatorId = operatorId.substring(0, 128);
        }
        return new AdminPrincipal(userId, safeEmail, operatorId, isAdmin);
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

    private static Long extractUserId(Claims claims) {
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
                    .tag("service", "execution-service")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    public record AdminPrincipal(Long userId, String email, String operatorId, boolean admin) {
        public AdminPrincipal(Long userId, String email, String operatorId) {
            this(userId, email, operatorId, true);
        }
    }
}
