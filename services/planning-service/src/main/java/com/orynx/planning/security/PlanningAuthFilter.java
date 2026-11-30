package com.orynx.planning.security;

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
import io.jsonwebtoken.security.SignatureException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/**
 * Step 39: Enforces RS256 + JWKS + Redis revocation (or explicit internal service-auth token)
 * on planning-service endpoints, failing closed on missing/invalid/revoked credentials.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class PlanningAuthFilter extends OncePerRequestFilter {

    private static final Set<String> PUBLIC_HEALTH_PATHS = Set.of(
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness"
    );

    private final PlanningJwksKeyResolver jwksKeyResolver;
    private final PlanningRedisRevocationService revocationService;
    private final MeterRegistry meterRegistry;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long clockSkewSeconds;
    private final String internalServiceAuthToken;

    @Autowired
    public PlanningAuthFilter(
            @Value("${orynx.jwt.jwks-uri:http://localhost:8081/.well-known/jwks.json}") String jwksUri,
            @Value("${orynx.jwt.jwks-allowed-hosts:auth-service,localhost,127.0.0.1}") String jwksAllowedHosts,
            @Value("${orynx.jwt.jwks-cache-ttl-seconds:300}") long jwksCacheTtlSeconds,
            @Value("${orynx.jwt.jwks-min-refresh-interval-seconds:10}") long jwksMinRefreshIntervalSeconds,
            @Value("${orynx.jwt.public-key-pem:}") String staticPublicKeyPem,
            @Value("${orynx.jwt.public-key-kid:orynx-key-1}") String staticKid,
            @Value("${orynx.jwt.issuer:orynx-auth}") String expectedIssuer,
            @Value("${orynx.jwt.audience:orynx-platform}") String expectedAudience,
            @Value("${orynx.jwt.clock-skew-seconds:0}") long clockSkewSeconds,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken,
            @Autowired(required = false) PlanningRedisRevocationService revocationService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.jwksKeyResolver = new PlanningJwksKeyResolver(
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
        this.internalServiceAuthToken = internalServiceAuthToken;
    }

    public PlanningAuthFilter(
            PlanningJwksKeyResolver jwksKeyResolver,
            PlanningRedisRevocationService revocationService,
            String internalServiceAuthToken
    ) {
        this.jwksKeyResolver = jwksKeyResolver;
        this.revocationService = revocationService;
        this.meterRegistry = null;
        this.expectedIssuer = "orynx-auth";
        this.expectedAudience = "orynx-platform";
        this.clockSkewSeconds = 0L;
        this.internalServiceAuthToken = internalServiceAuthToken;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (isPublicHealthRequest(request.getMethod(), path)) {
            filterChain.doFilter(request, response);
            return;
        }

        // 1. Check explicit internal service-to-service credential if present
        String serviceAuthHeader = request.getHeader("X-Service-Auth");
        if (serviceAuthHeader != null && !serviceAuthHeader.isBlank()) {
            if (isValidServiceToken(serviceAuthHeader.trim())) {
                filterChain.doFilter(request, response);
                return;
            }
            recordFailure("invalid_signature");
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid service authentication credential");
            return;
        }

        // 2. Require Bearer RS256 JWT
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing or invalid Authorization header");
            return;
        }
        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            recordFailure("malformed");
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Bearer token is empty");
            return;
        }

        try {
            Claims claims = parseAndValidateToken(token);
            if (revocationService != null) {
                Long userId = extractUserId(claims);
                Date iatDate = claims.getIssuedAt();
                Instant iat = iatDate != null ? iatDate.toInstant() : null;
                PlanningRedisRevocationService.Status status =
                        revocationService.checkRevocation(claims.getId(), userId, iat);
                if (status == PlanningRedisRevocationService.Status.REVOKED) {
                    recordFailure("revoked");
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Token has been revoked");
                    return;
                }
                if (status == PlanningRedisRevocationService.Status.INFRA_UNAVAILABLE) {
                    writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Token revocation service temporarily unavailable");
                    return;
                }
            }
            filterChain.doFilter(request, response);
        } catch (ExpiredJwtException ex) {
            recordFailure("expired");
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "JWT token has expired");
        } catch (SignatureException ex) {
            recordFailure("invalid_signature");
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid JWT token signature or format");
        } catch (MalformedJwtException ex) {
            recordFailure("malformed");
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid JWT token signature or format");
        } catch (JwtException | IllegalArgumentException ex) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid JWT token signature or format");
        }
    }

    private Claims parseAndValidateToken(String token) {
        long skew = Math.max(0L, clockSkewSeconds);
        String resolvedIssuer = (expectedIssuer != null && !expectedIssuer.isBlank()) ? expectedIssuer.trim() : "orynx-auth";
        String resolvedAudience = (expectedAudience != null && !expectedAudience.isBlank()) ? expectedAudience.trim() : "orynx-platform";

        Jws<Claims> jws = Jwts.parserBuilder()
                .setAllowedClockSkewSeconds(skew)
                .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                    @Override
                    public Key resolveSigningKey(JwsHeader header, Claims c) {
                        String alg = header != null ? header.getAlgorithm() : null;
                        if (!SignatureAlgorithm.RS256.getValue().equals(alg)) {
                            recordFailure("unsupported_alg");
                            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
                        }
                        String kid = header.getKeyId();
                        if (kid == null || kid.isBlank()) {
                            recordFailure("unknown_kid");
                            throw new UnsupportedJwtException("JWT missing required kid header");
                        }
                        RSAPublicKey pub = jwksKeyResolver != null ? jwksKeyResolver.resolveKey(kid) : null;
                        if (pub == null) {
                            recordFailure("unknown_kid");
                            throw new UnsupportedJwtException("Unknown JWT kid");
                        }
                        return pub;
                    }
                })
                .build()
                .parseClaimsJws(token);

        Claims claims = jws.getBody();
        if (claims.getExpiration() == null || claims.getIssuedAt() == null
                || claims.getSubject() == null || claims.getSubject().isBlank()
                || claims.getId() == null || claims.getId().isBlank()) {
            recordFailure("missing_claims");
            throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT claims");
        }
        if (claims.getIssuedAt().toInstant().isAfter(Instant.now().plusSeconds(skew))) {
            recordFailure("malformed");
            throw new IncorrectClaimException(jws.getHeader(), claims, "JWT issued-at is in the future");
        }
        if (!resolvedIssuer.equals(claims.getIssuer())) {
            recordFailure("invalid_issuer");
            throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
        }
        String aud = claims.getAudience();
        if (!resolvedAudience.equals(aud) && !"orynx-planning".equals(aud)) {
            recordFailure("invalid_audience");
            throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
        }
        return claims;
    }

    private boolean isValidServiceToken(String candidate) {
        if (internalServiceAuthToken == null || internalServiceAuthToken.isBlank()) {
            return false;
        }
        byte[] expectedBytes = internalServiceAuthToken.trim().getBytes(StandardCharsets.UTF_8);
        if (expectedBytes.length < 32) {
            log.error("Configured internal service-auth token is shorter than 32 bytes; rejecting (fail-closed)");
            return false;
        }
        return MessageDigest.isEqual(
                expectedBytes,
                candidate.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static boolean isPublicHealthRequest(String method, String rawPath) {
        if (rawPath == null || method == null) {
            return false;
        }
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return false;
        }
        if (rawPath.contains(";") || rawPath.contains("..")) {
            return false;
        }
        String normalized = rawPath.replaceAll("/+", "/");
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return PUBLIC_HEALTH_PATHS.contains(normalized.toLowerCase(Locale.ROOT));
    }

    private static Long extractUserId(Claims claims) {
        Object val = claims.get("userId");
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val != null) {
            try {
                return Long.parseLong(val.toString().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void recordFailure(String reason) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.validation.failures")
                    .tag("service", "planning-service")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                String.format("{\"status\":%d,\"error\":\"%s\",\"message\":\"%s\"}",
                        status, status == 503 ? "Service Unavailable" : "Unauthorized", message)
        );
    }
}
