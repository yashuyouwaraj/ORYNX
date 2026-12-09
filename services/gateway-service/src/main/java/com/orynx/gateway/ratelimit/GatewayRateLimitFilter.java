package com.orynx.gateway.ratelimit;

import lombok.RequiredArgsConstructor;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Global gateway rate-limiting filter running after JwtAuthenticationFilter (-1)
 * so verified X-User-Id headers can be used for per-user API quotas.
 */
@Component
@RequiredArgsConstructor
public class GatewayRateLimitFilter implements GlobalFilter, Ordered {

    public static final String HEADER_LIMIT = "X-RateLimit-Limit";
    public static final String HEADER_REMAINING = "X-RateLimit-Remaining";
    public static final String HEADER_RESET = "X-RateLimit-Reset";
    public static final String HEADER_STATUS = "X-RateLimit-Status";

    private final GatewayRateLimitService rateLimitService;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!rateLimitService.isEnabled()) {
            return chain.filter(exchange);
        }

        ServerHttpRequest request = exchange.getRequest();
        if (HttpMethod.OPTIONS.equals(request.getMethod())) {
            return chain.filter(exchange);
        }

        String path = request.getURI().getRawPath();
        if (path == null || path.startsWith("/actuator/") || "/.well-known/jwks.json".equals(path)) {
            return chain.filter(exchange);
        }

        String tier = classifyTier(path);
        String identity = resolveIdentity(request, tier, path);

        return rateLimitService.checkLimit(tier, identity)
                .flatMap(decision -> {
                    ServerHttpResponse response = exchange.getResponse();
                    response.getHeaders().set(HEADER_LIMIT, String.valueOf(decision.limit()));
                    response.getHeaders().set(HEADER_REMAINING, String.valueOf(decision.remaining()));
                    response.getHeaders().set(HEADER_RESET, String.valueOf(decision.resetEpochSeconds()));
                    if (decision.degraded()) {
                        response.getHeaders().set(HEADER_STATUS, "degraded");
                    }

                    if (!decision.allowed()) {
                        if (decision.degraded()) {
                            return writeError(response, HttpStatus.SERVICE_UNAVAILABLE,
                                    "Rate limiting backing store unavailable", decision.retryAfterSeconds());
                        }
                        return writeError(response, HttpStatus.TOO_MANY_REQUESTS,
                                "Rate limit exceeded", decision.retryAfterSeconds());
                    }

                    return chain.filter(exchange);
                });
    }

    public static String classifyTier(String rawPath) {
        String normalized = normalizePath(rawPath);
        if ("/api/v1/users/login".equals(normalized) || "/api/v1/users/register".equals(normalized)) {
            return "auth";
        }
        if (normalized.startsWith("/api/v1/webhooks/ingest/")) {
            return "webhook_ingest";
        }
        if (normalized.startsWith("/api/v1/forms/submit/")) {
            return "form_submit";
        }
        return "api";
    }

    public static String resolveIdentity(ServerHttpRequest request, String tier, String rawPath) {
        String clientIp = extractClientIp(request);
        if ("api".equals(tier)) {
            String userId = request.getHeaders().getFirst("X-User-Id");
            if (userId != null && !userId.isBlank()) {
                return "user:" + sanitizeKeySegment(userId.trim(), "unknown");
            }
            return "ip:" + clientIp;
        }
        if ("webhook_ingest".equals(tier)) {
            String normalized = normalizePath(rawPath);
            String prefix = "/api/v1/webhooks/ingest/";
            String suffix = normalized.startsWith(prefix) ? normalized.substring(prefix.length()) : "";
            int slash = suffix.indexOf('/');
            String rawTriggerKey = slash >= 0 ? suffix.substring(0, slash) : suffix;
            String safeTriggerKey = sanitizeKeySegment(rawTriggerKey, "invalid");
            return "trigger:" + safeTriggerKey + ":ip:" + clientIp;
        }
        if ("form_submit".equals(tier)) {
            String normalized = normalizePath(rawPath);
            String prefix = "/api/v1/forms/submit/";
            String suffix = normalized.startsWith(prefix) ? normalized.substring(prefix.length()) : "";
            int slash = suffix.indexOf('/');
            String rawFormKey = slash >= 0 ? suffix.substring(0, slash) : suffix;
            String safeFormKey = sanitizeKeySegment(rawFormKey, "invalid");
            return "form:" + safeFormKey + ":ip:" + clientIp;
        }
        return "ip:" + clientIp;
    }

    static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "/";
        }
        String collapsed = rawPath.replaceAll("/+", "/");
        StringBuilder sb = new StringBuilder(collapsed.length());
        for (String segment : collapsed.split("/")) {
            if (segment.isEmpty()) continue;
            int semi = segment.indexOf(';');
            String clean = semi >= 0 ? segment.substring(0, semi) : segment;
            if (!clean.isEmpty()) {
                sb.append('/').append(clean.toLowerCase(java.util.Locale.ROOT));
            }
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private static String sanitizeKeySegment(String raw, String fallback) {
        if (raw == null || raw.isBlank() || raw.length() > 64) {
            return fallback;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return fallback;
            }
        }
        return raw;
    }

    private static String extractClientIp(ServerHttpRequest request) {
        InetSocketAddress remote = request.getRemoteAddress();
        if (remote != null && remote.getAddress() != null) {
            return remote.getAddress().getHostAddress();
        }
        return "unknown";
    }

    private static Mono<Void> writeError(
            ServerHttpResponse response,
            HttpStatus status,
            String message,
            long retryAfterSeconds
    ) {
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        if (retryAfterSeconds > 0) {
            response.getHeaders().set("Retry-After", String.valueOf(retryAfterSeconds));
        }
        String body = "{\"status\":" + status.value() + ",\"error\":\"" + message + "\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return 0;
    }
}
