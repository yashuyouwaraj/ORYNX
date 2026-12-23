package com.orynx.gateway.filter;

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
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/**
 * Shared JWT authentication validation, Actuator path normalization, and unauthorized response
 * helpers for Gateway filters.
 */
@Slf4j
final class GatewayJwtSupport {

    static final Set<String> PUBLIC_ACTUATOR_PATHS = Set.of(
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness"
    );

    private GatewayJwtSupport() {
    }

    static String extractRawPath(ServerHttpRequest request) {
        if (request == null) {
            return null;
        }
        String rawPath = request.getURI().getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = request.getPath().value();
        }
        return rawPath;
    }

    static String normalizePath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String normalized = rawPath.replaceAll("/+", "/");
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    static boolean isActuatorPath(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        String normalized = normalizePath(rawPath);
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.equals("/actuator") || lower.startsWith("/actuator/") || lower.startsWith("/actuator;")) {
            return true;
        }
        String rawLower = rawPath.toLowerCase(Locale.ROOT);
        return rawLower.contains("/actuator") && (rawPath.contains(";") || rawPath.contains(".."));
    }

    static boolean isPublicActuatorHealthRequest(ServerHttpRequest request) {
        if (request == null) {
            return false;
        }
        HttpMethod method = request.getMethod();
        if (method != HttpMethod.GET && method != HttpMethod.HEAD) {
            return false;
        }
        String rawPath = extractRawPath(request);
        if (rawPath == null || rawPath.contains(";") || rawPath.contains("..")) {
            return false;
        }
        return PUBLIC_ACTUATOR_PATHS.contains(normalizePath(rawPath));
    }

    /**
     * Extracts and validates the Bearer JWT from the request using RS256 + JWKS
     * (or optional explicit legacy HS256 migration mode when enabled).
     */
    static ValidationOutcome validateRequest(
            ServerHttpRequest request,
            GatewayJwksKeyResolver jwksResolver,
            String expectedIssuer,
            String expectedAudience,
            long clockSkewSeconds,
            boolean legacyHs256Enabled,
            String legacySecret,
            MeterRegistry meterRegistry
    ) {
        String path = request.getPath().value();
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            log.warn("Unauthorized request to protected endpoint {}: Missing Bearer Authorization header", path);
            return ValidationOutcome.unauthorized("Missing or invalid Authorization header");
        }

        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            recordFailure(meterRegistry, "malformed");
            return ValidationOutcome.unauthorized("Bearer token is empty");
        }

        if (jwksResolver == null && (!legacyHs256Enabled || legacySecret == null || legacySecret.isEmpty())) {
            log.error("JWT verification keys are not configured for request to {}", path);
            recordFailure(meterRegistry, "unknown_kid");
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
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
                                    recordFailure(meterRegistry, "unknown_kid");
                                    throw new UnsupportedJwtException("JWT missing required kid header");
                                }
                                RSAPublicKey pub = jwksResolver != null ? jwksResolver.resolveKey(kid) : null;
                                if (pub == null) {
                                    recordFailure(meterRegistry, "unknown_kid");
                                    throw new UnsupportedJwtException("Unknown JWT kid");
                                }
                                return pub;
                            }
                            if (SignatureAlgorithm.HS256.getValue().equals(alg) && legacyHs256Enabled
                                    && legacySecret != null && legacySecret.getBytes(StandardCharsets.UTF_8).length >= 32) {
                                return Keys.hmacShaKeyFor(legacySecret.getBytes(StandardCharsets.UTF_8));
                            }
                            recordFailure(meterRegistry, "unsupported_alg");
                            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
                        }
                    })
                    .build()
                    .parseClaimsJws(token);

            Claims claims = jws.getBody();
            if (claims.getExpiration() == null) {
                recordFailure(meterRegistry, "missing_claims");
                return ValidationOutcome.unauthorized("Token missing required expiration claim");
            }
            if (claims.getIssuedAt() == null) {
                recordFailure(meterRegistry, "missing_claims");
                return ValidationOutcome.unauthorized("Token missing required issued-at claim");
            }
            if (claims.getIssuedAt().toInstant().isAfter(Instant.now().plusSeconds(skew))) {
                recordFailure(meterRegistry, "malformed");
                return ValidationOutcome.unauthorized("Invalid JWT issued-at claim");
            }
            if (claims.getSubject() == null || claims.getSubject().isBlank()) {
                recordFailure(meterRegistry, "missing_claims");
                return ValidationOutcome.unauthorized("Token missing required subject claim");
            }
            if (claims.getId() == null || claims.getId().isBlank()) {
                recordFailure(meterRegistry, "missing_claims");
                return ValidationOutcome.unauthorized("Token missing required jti claim");
            }
            String iss = claims.getIssuer();
            if (!resolvedIssuer.equals(iss)) {
                log.warn("Rejected JWT with invalid issuer on {}", path);
                recordFailure(meterRegistry, "invalid_issuer");
                return ValidationOutcome.unauthorized("Invalid JWT issuer");
            }
            String aud = claims.getAudience();
            if (!resolvedAudience.equals(aud)) {
                log.warn("Rejected JWT with invalid audience on {}", path);
                recordFailure(meterRegistry, "invalid_audience");
                return ValidationOutcome.unauthorized("Invalid JWT audience");
            }
            if (claims.get("userId") == null) {
                log.warn("JWT token missing userId claim for request to {}", path);
                recordFailure(meterRegistry, "missing_claims");
                return ValidationOutcome.unauthorized("Token missing required userId claim");
            }

            return ValidationOutcome.valid(claims);
        } catch (ExpiredJwtException ex) {
            log.warn("Expired JWT token for request to {}: {}", path, ex.getMessage());
            recordFailure(meterRegistry, "expired");
            return ValidationOutcome.unauthorized("JWT token has expired");
        } catch (SignatureException ex) {
            log.warn("Invalid JWT signature for request to {}", path);
            recordFailure(meterRegistry, "invalid_signature");
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
        } catch (MalformedJwtException ex) {
            log.warn("Malformed JWT token for request to {}", path);
            recordFailure(meterRegistry, "malformed");
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
        } catch (IncorrectClaimException ex) {
            recordFailure(meterRegistry, "invalid_issuer");
            return ValidationOutcome.unauthorized("Invalid JWT claims");
        } catch (MissingClaimException ex) {
            recordFailure(meterRegistry, "missing_claims");
            return ValidationOutcome.unauthorized("Token missing required claims");
        } catch (JwtException | IllegalArgumentException ex) {
            log.warn("Invalid JWT token for request to {}: {}", path, ex.getMessage());
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
        }
    }

    private static void recordFailure(MeterRegistry meterRegistry, String reason) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.validation.failures")
                    .tag("service", "gateway-service")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }

    static boolean isAdminPath(ServerHttpRequest request) {
        if (request == null) {
            return false;
        }
        String rawPath = extractRawPath(request);
        String decodedPath = request.getPath().pathWithinApplication().value();
        return isAdminPath(rawPath) || isAdminPath(decodedPath);
    }

    static boolean isAdminPath(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        String candidate = rawPath;
        for (int pass = 0; pass < 3; pass++) {
            if (matchesAdminPath(candidate)) {
                return true;
            }
            if (candidate.indexOf('%') < 0) {
                break;
            }
            try {
                String decoded = URLDecoder.decode(candidate, StandardCharsets.UTF_8);
                if (decoded.equals(candidate)) {
                    break;
                }
                candidate = decoded;
            } catch (IllegalArgumentException ex) {
                // Malformed percent-encoding on a path targeting /api/v1/: fail closed as admin path
                return rawPath.toLowerCase(Locale.ROOT).startsWith("/api/v1/");
            }
        }
        return matchesAdminPath(candidate);
    }

    private static boolean matchesAdminPath(String path) {
        String normalized = normalizePath(path);
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.equals("/api/v1/admin") || lower.startsWith("/api/v1/admin/") || lower.startsWith("/api/v1/admin;")) {
            return true;
        }
        String rawLower = path.toLowerCase(Locale.ROOT);
        return rawLower.contains("/api/v1/admin") && (path.contains(";") || path.contains(".."));
    }

    static boolean hasPathTraversalOrMatrixSegment(String rawPath) {
        if (rawPath == null) {
            return false;
        }
        String candidate = rawPath;
        for (int pass = 0; pass < 3; pass++) {
            String lower = candidate.toLowerCase(Locale.ROOT);
            if (candidate.contains("..")
                    || candidate.contains(";")
                    || candidate.contains("\\")
                    || lower.contains("%2e")
                    || lower.contains("%3b")
                    || lower.contains("%2f")
                    || lower.contains("%5c")) {
                return true;
            }
            if (candidate.indexOf('%') < 0) {
                return false;
            }
            try {
                String decoded = java.net.URLDecoder.decode(candidate, java.nio.charset.StandardCharsets.UTF_8);
                if (decoded.equals(candidate)) {
                    return true;
                }
                candidate = decoded;
            } catch (IllegalArgumentException ex) {
                return true;
            }
        }
        // Fail closed if percent-encoding remains after 3 decoding passes.
        return candidate.indexOf('%') >= 0 || candidate.contains("..") || candidate.contains(";") || candidate.contains("\\");
    }

    static boolean hasAdminRole(Claims claims) {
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

    static Mono<Void> handleUnauthorized(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String body = String.format("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"%s\"}", message);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    static Mono<Void> handleForbidden(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String body = String.format("{\"status\":403,\"error\":\"Forbidden\",\"message\":\"%s\"}", message);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    static Mono<Void> handleServiceUnavailable(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String body = String.format("{\"status\":503,\"error\":\"Service Unavailable\",\"message\":\"%s\"}", message);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    record ValidationOutcome(Claims claims, String errorMessage) {
        static ValidationOutcome valid(Claims claims) {
            return new ValidationOutcome(claims, null);
        }

        static ValidationOutcome unauthorized(String errorMessage) {
            return new ValidationOutcome(null, errorMessage);
        }

        boolean isValid() {
            return claims != null;
        }
    }
}
