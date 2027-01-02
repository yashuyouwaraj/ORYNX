package com.orynx.gateway.filter;

import io.jsonwebtoken.Claims;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Date;
import java.util.List;

@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String HEADER_USER_EMAIL = "X-User-Email";
    public static final String HEADER_USER_ROLE = "X-Role";
    public static final String HEADER_SERVICE_AUTH = "X-Service-Auth";

    private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
            "/api/v1/auth",
            "/api/v1/platform",
            "/api/v1/webhooks/ingest/",
            "/api/v1/forms/public/",
            "/api/v1/forms/submit/",
            "/api/v1/connectors/ingress/",
            "/api/v1/http-triggers/invoke/",
            "/api/v1/billing/webhooks/"
    );

    private static final List<String> EXACT_PUBLIC_PATHS = List.of(
            "/api/v1/users/register",
            "/api/v1/users/login",
            "/.well-known/jwks.json",
            "/ws"
    );

    private final GatewayJwksKeyResolver jwksKeyResolver;
    private final GatewayRedisRevocationService revocationService;
    private final MeterRegistry meterRegistry;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long clockSkewSeconds;
    private final boolean legacyHs256Enabled;
    private final String legacySecret;

    @Autowired
    public JwtAuthenticationFilter(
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
            @Autowired(required = false) GatewayRedisRevocationService revocationService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.jwksKeyResolver = new GatewayJwksKeyResolver(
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

    public JwtAuthenticationFilter(
            GatewayJwksKeyResolver jwksKeyResolver,
            GatewayRedisRevocationService revocationService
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

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        // Security requirement: Remove/overwrite any client-supplied identity headers to prevent spoofing
        ServerHttpRequest.Builder mutatedRequestBuilder = request.mutate()
                .headers(httpHeaders -> {
                    httpHeaders.remove(HEADER_USER_ID);
                    httpHeaders.remove(HEADER_USER_EMAIL);
                    httpHeaders.remove(HEADER_USER_ROLE);
                    httpHeaders.remove(HEADER_SERVICE_AUTH);
                });

        // Never expose internal service-to-service endpoints through the public gateway
        if (isInternalServicePath(request)) {
            exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }

        // Whitelist public endpoints and CORS preflight OPTIONS requests
        if (org.springframework.http.HttpMethod.OPTIONS.equals(request.getMethod()) || isPublicRequest(request)) {
            return chain.filter(exchange.mutate().request(mutatedRequestBuilder.build()).build());
        }

        GatewayJwtSupport.ValidationOutcome outcome = validateRequest(request);
        if (!outcome.isValid()) {
            return GatewayJwtSupport.handleUnauthorized(exchange, outcome.errorMessage());
        }

        Claims claims = outcome.claims();
        Long userIdLong = extractUserIdLong(claims);
        String jti = claims.getId();
        Date iatDate = claims.getIssuedAt();
        Instant issuedAt = iatDate != null ? iatDate.toInstant() : null;

        Mono<GatewayRedisRevocationService.Status> revocationMono = (revocationService != null)
                ? revocationService.checkRevocation(jti, userIdLong, issuedAt)
                : Mono.just(GatewayRedisRevocationService.Status.VALID);

        return revocationMono.flatMap(status -> {
            if (status == GatewayRedisRevocationService.Status.REVOKED) {
                if (meterRegistry != null) {
                    Counter.builder("orynx.jwt.validation.failures")
                            .tag("service", "gateway-service")
                            .tag("reason", "revoked")
                            .register(meterRegistry)
                            .increment();
                }
                return GatewayJwtSupport.handleUnauthorized(exchange, "Token has been revoked");
            }
            if (status == GatewayRedisRevocationService.Status.INFRA_UNAVAILABLE) {
                return GatewayJwtSupport.handleServiceUnavailable(
                        exchange,
                        "Token revocation service temporarily unavailable"
                );
            }

            // Step 34: Defense-in-depth ADMIN role gate for /api/v1/admin/** (raw + decoded path)
            if (GatewayJwtSupport.isAdminPath(request) && !GatewayJwtSupport.hasAdminRole(claims)) {
                return GatewayJwtSupport.handleForbidden(exchange, "ADMIN role is required");
            }

            String userId = claims.get("userId").toString();
            String email = claims.getSubject();

            // Inject cryptographically verified identity headers downstream
            mutatedRequestBuilder.header(HEADER_USER_ID, userId);
            if (email != null && !email.isBlank()) {
                mutatedRequestBuilder.header(HEADER_USER_EMAIL, email);
            }

            return chain.filter(exchange.mutate().request(mutatedRequestBuilder.build()).build());
        });
    }

    GatewayJwtSupport.ValidationOutcome validateRequest(ServerHttpRequest request) {
        return GatewayJwtSupport.validateRequest(
                request,
                jwksKeyResolver,
                expectedIssuer,
                expectedAudience,
                clockSkewSeconds,
                legacyHs256Enabled,
                legacySecret,
                meterRegistry
        );
    }

    private static Long extractUserIdLong(Claims claims) {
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

    private boolean isPublicRequest(ServerHttpRequest request) {
        String rawPath = GatewayJwtSupport.extractRawPath(request);
        if (rawPath == null) {
            return false;
        }
        if (GatewayJwtSupport.isActuatorPath(rawPath)) {
            return GatewayJwtSupport.isPublicActuatorHealthRequest(request);
        }
        if (GatewayJwtSupport.hasPathTraversalOrMatrixSegment(rawPath)) {
            return false;
        }
        if (EXACT_PUBLIC_PATHS.contains(rawPath)) {
            return true;
        }
        if (rawPath.matches("^/api/v1/connectors/oauth/[^/]+/callback$")) {
            return true;
        }
        for (String prefix : PUBLIC_PATH_PREFIXES) {
            if (rawPath.startsWith(prefix)) {
                return true;
            }
        }
        if (rawPath.startsWith("/ws/")) {
            return true;
        }
        return false;
    }

    static boolean isInternalServicePath(ServerHttpRequest request) {
        if (request == null) {
            return false;
        }
        String rawPath = GatewayJwtSupport.extractRawPath(request);
        String decodedPath = request.getPath().pathWithinApplication().value();
        return matchesInternalPrefix(rawPath) || matchesInternalPrefix(decodedPath);
    }

    private static boolean matchesInternalPrefix(String path) {
        if (path == null) {
            return false;
        }
        String candidate = path;
        for (int pass = 0; pass < 3; pass++) {
            String normalized = normalizePathForInternalCheck(candidate);
            if ("/api/v1/internal".equals(normalized)
                    || normalized.startsWith("/api/v1/internal/")
                    || "/api/v1/memory/internal".equals(normalized)
                    || normalized.startsWith("/api/v1/memory/internal/")
                    || normalized.contains("/api/v1/internal/")
                    || normalized.contains("/api/v1/memory/internal/")) {
                return true;
            }
            if (candidate.indexOf('%') < 0) {
                break;
            }
            try {
                String decoded = java.net.URLDecoder.decode(candidate, java.nio.charset.StandardCharsets.UTF_8);
                if (decoded.equals(candidate)) {
                    break;
                }
                candidate = decoded;
            } catch (IllegalArgumentException ex) {
                break;
            }
        }
        return false;
    }

    private static String normalizePathForInternalCheck(String path) {
        String unified = path.replace('\\', '/');
        java.util.Deque<String> segments = new java.util.ArrayDeque<>();
        for (String rawSegment : unified.split("/")) {
            int semi = rawSegment.indexOf(';');
            String segment = semi >= 0 ? rawSegment.substring(0, semi) : rawSegment;
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            segments.addLast(segment);
        }
        return ("/" + String.join("/", segments)).toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public int getOrder() {
        return -1; // Highest precedence before correlation and logging filters
    }
}
