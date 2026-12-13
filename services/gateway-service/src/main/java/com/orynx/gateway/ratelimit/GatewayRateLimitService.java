package com.orynx.gateway.ratelimit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Distributed Redis-backed fixed-window rate limiter using atomic Lua INCR+PEXPIRE.
 * Safe across multiple gateway instances.
 */
@Service
@Slf4j
public class GatewayRateLimitService {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            "local count = redis.call('INCR', KEYS[1]) " +
                    "if count == 1 then redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1])) end " +
                    "local ttl = redis.call('PTTL', KEYS[1]) " +
                    "if ttl < 0 then redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1])) ttl = tonumber(ARGV[1]) end " +
                    "return {count, ttl}",
            List.class
    );

    public record Decision(
            boolean allowed,
            boolean degraded,
            long limit,
            long remaining,
            long resetEpochSeconds,
            long retryAfterSeconds
    ) {

        public String summary() {
            return String.format("allowed=%b limit=%d remaining=%d reset=%d retryAfter=%d",
                    allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds);
        }
    }

    private final ReactiveStringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final boolean failClosed;
    private final String keyPrefix;
    private final long redisTimeoutMs;
    private final long windowSeconds;
    private final long apiLimit;
    private final long authLimit;
    private final long webhookIngestLimit;
    private final long formSubmitLimit;

    public GatewayRateLimitService(
            ReactiveStringRedisTemplate redisTemplate,
            MeterRegistry meterRegistry,
            boolean enabled,
            boolean failClosed,
            String keyPrefix,
            long redisTimeoutMs,
            long windowSeconds,
            long apiLimit,
            long authLimit,
            long webhookIngestLimit
    ) {
        this(redisTemplate, meterRegistry, enabled, failClosed, keyPrefix, redisTimeoutMs,
                windowSeconds, apiLimit, authLimit, webhookIngestLimit, 30L);
    }

    @Autowired
    public GatewayRateLimitService(
            @Autowired(required = false) ReactiveStringRedisTemplate redisTemplate,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.rate-limit.enabled:true}") boolean enabled,
            @Value("${orynx.rate-limit.fail-closed:false}") boolean failClosed,
            @Value("${orynx.rate-limit.redis-key-prefix:orynx:gateway:rl:}") String keyPrefix,
            @Value("${orynx.rate-limit.redis-timeout-ms:1000}") long redisTimeoutMs,
            @Value("${orynx.rate-limit.window-seconds:60}") long windowSeconds,
            @Value("${orynx.rate-limit.api-limit:120}") long apiLimit,
            @Value("${orynx.rate-limit.auth-limit:20}") long authLimit,
            @Value("${orynx.rate-limit.webhook-ingest-limit:60}") long webhookIngestLimit,
            @Value("${orynx.rate-limit.form-submit-limit:30}") long formSubmitLimit
    ) {
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.failClosed = failClosed;
        this.keyPrefix = (keyPrefix != null && !keyPrefix.isBlank()) ? keyPrefix : "orynx:gateway:rl:";
        this.redisTimeoutMs = Math.max(100L, redisTimeoutMs);
        this.windowSeconds = Math.max(1L, windowSeconds);
        this.apiLimit = Math.max(1L, apiLimit);
        this.authLimit = Math.max(1L, authLimit);
        this.webhookIngestLimit = Math.max(1L, webhookIngestLimit);
        this.formSubmitLimit = Math.max(1L, formSubmitLimit);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long limitForTier(String tier) {
        return switch (tier) {
            case "auth" -> authLimit;
            case "webhook_ingest" -> webhookIngestLimit;
            case "form_submit" -> formSubmitLimit;
            default -> apiLimit;
        };
    }

    public Mono<Decision> checkLimit(String tier, String identityKey) {
        long limit = limitForTier(tier);
        long windowMs = windowSeconds * 1000L;
        long fallbackReset = Instant.now().getEpochSecond() + windowSeconds;

        if (!enabled) {
            return Mono.just(new Decision(true, false, limit, limit, fallbackReset, 0L));
        }
        if (redisTemplate == null) {
            return Mono.just(handleStoreUnavailable(tier, limit, fallbackReset));
        }

        String redisKey = keyPrefix + tier + ":" + identityKey;
        return redisTemplate.execute(FIXED_WINDOW_SCRIPT, List.of(redisKey), List.of(String.valueOf(windowMs)))
                .next()
                .timeout(Duration.ofMillis(redisTimeoutMs))
                .map(result -> {
                    long count = parseLongAt(result, 0, 1L);
                    long ttlMs = parseLongAt(result, 1, windowMs);
                    long retryAfterSec = Math.max(1L, (ttlMs + 999L) / 1000L);
                    long resetEpochSec = Instant.now().getEpochSecond() + retryAfterSec;
                    boolean allowed = count <= limit;
                    long remaining = Math.max(0L, limit - count);
                    recordOutcome(tier, allowed ? "allowed" : "rejected");
                    return new Decision(allowed, false, limit, remaining, resetEpochSec, allowed ? 0L : retryAfterSec);
                })
                .onErrorResume(ex -> {
                    log.warn("Gateway rate-limit Redis check failed for tier={}: {}", tier, ex.getMessage());
                    return Mono.just(handleStoreUnavailable(tier, limit, fallbackReset));
                });
    }

    private Decision handleStoreUnavailable(String tier, long limit, long fallbackReset) {
        recordOutcome(tier, "degraded");
        if (failClosed) {
            return new Decision(false, true, limit, 0L, fallbackReset, 1L);
        }
        return new Decision(true, true, limit, limit, fallbackReset, 0L);
    }

    private static long parseLongAt(List<?> list, int index, long fallback) {
        if (list == null || index >= list.size() || list.get(index) == null) {
            return fallback;
        }
        Object val = list.get(index);
        if (val instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(val.toString());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private void recordOutcome(String tier, String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.gateway.ratelimit.total")
                    .tag("tier", tier)
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
