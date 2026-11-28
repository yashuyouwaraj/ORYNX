package com.orynx.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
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
     * Extracts and validates the Bearer JWT from the request, invoking onValid on success or writing 401 on failure.
     */
    static ValidationOutcome validateRequest(ServerHttpRequest request, String secret) {
        String path = request.getPath().value();
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            log.warn("Unauthorized request to protected endpoint {}: Missing Bearer Authorization header", path);
            return ValidationOutcome.unauthorized("Missing or invalid Authorization header");
        }

        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            return ValidationOutcome.unauthorized("Bearer token is empty");
        }

        if (secret == null || secret.isEmpty()) {
            log.error("JWT secret is not configured for request to {}", path);
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
        }

        try {
            Key signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
            Jws<Claims> jws = Jwts.parserBuilder()
                    .setSigningKey(signingKey)
                    .build()
                    .parseClaimsJws(token);

            String alg = jws.getHeader() != null ? jws.getHeader().getAlgorithm() : null;
            if (!SignatureAlgorithm.HS256.getValue().equals(alg)) {
                log.warn("Rejected JWT with unsupported algorithm '{}' on {}", alg, path);
                return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
            }

            Claims claims = jws.getBody();
            if (claims.getExpiration() == null) {
                log.warn("Rejected JWT missing required expiration claim on {}", path);
                return ValidationOutcome.unauthorized("Token missing required expiration claim");
            }
            String iss = claims.getIssuer();
            if (iss != null && !"orynx-auth".equals(iss)) {
                log.warn("Rejected JWT with invalid issuer on {}", path);
                return ValidationOutcome.unauthorized("Invalid JWT issuer");
            }
            String aud = claims.getAudience();
            if (aud != null && !"orynx-platform".equals(aud)) {
                log.warn("Rejected JWT with invalid audience on {}", path);
                return ValidationOutcome.unauthorized("Invalid JWT audience");
            }

            if (claims.get("userId") == null) {
                log.warn("JWT token missing userId claim for request to {}", path);
                return ValidationOutcome.unauthorized("Token missing required userId claim");
            }

            return ValidationOutcome.valid(claims);
        } catch (ExpiredJwtException ex) {
            log.warn("Expired JWT token for request to {}: {}", path, ex.getMessage());
            return ValidationOutcome.unauthorized("JWT token has expired");
        } catch (JwtException | IllegalArgumentException ex) {
            log.warn("Invalid JWT token for request to {}: {}", path, ex.getMessage());
            return ValidationOutcome.unauthorized("Invalid JWT token signature or format");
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
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return rawPath.contains("..") || rawPath.contains(";") || lower.contains("%2e") || lower.contains("%3b");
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
