package com.orynx.gateway.filter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Step 39: Reactive Redis-backed distributed JWT revocation checker for gateway-service.
 * Fail-closed by default when Redis is unavailable.
 */
@Service
@Slf4j
public class GatewayRedisRevocationService {

    public enum Status {
        VALID,
        REVOKED,
        INFRA_UNAVAILABLE
    }

    private final ReactiveStringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final boolean failClosed;
    private final String keyPrefix;
    private final long timeoutMs;

    @Autowired
    public GatewayRedisRevocationService(
            @Autowired(required = false) ReactiveStringRedisTemplate redisTemplate,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.jwt.revocation.enabled:true}") boolean enabled,
            @Value("${orynx.jwt.revocation.fail-closed:true}") boolean failClosed,
            @Value("${orynx.jwt.revocation.redis-key-prefix:orynx:auth:revoked:}") String keyPrefix,
            @Value("${orynx.jwt.revocation.redis-timeout-ms:1500}") long timeoutMs
    ) {
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.failClosed = failClosed;
        this.keyPrefix = (keyPrefix != null && !keyPrefix.isBlank()) ? keyPrefix : "orynx:auth:revoked:";
        this.timeoutMs = Math.max(100L, timeoutMs);
    }

    public Mono<Status> checkRevocation(String jti, Long userId, Instant issuedAt) {
        if (!enabled) {
            return Mono.just(Status.VALID);
        }
        if (redisTemplate == null) {
            recordOutcome("error");
            return Mono.just(failClosed ? Status.INFRA_UNAVAILABLE : Status.VALID);
        }

        String jtiKey = keyPrefix + "jti:" + sha256Hex(jti);
        Mono<Boolean> jtiCheck = redisTemplate.hasKey(jtiKey);
        Mono<String> userCheck = (userId != null)
                ? redisTemplate.opsForValue().get(keyPrefix + "user:" + userId + ":valid_after").defaultIfEmpty("")
                : Mono.just("");

        return Mono.zip(jtiCheck, userCheck)
                .timeout(Duration.ofMillis(timeoutMs))
                .map(tuple -> {
                    if (Boolean.TRUE.equals(tuple.getT1())) {
                        recordOutcome("revoked");
                        return Status.REVOKED;
                    }
                    String validAfterRaw = tuple.getT2();
                    if (validAfterRaw != null && !validAfterRaw.isBlank()) {
                        try {
                            long validAfterEpochMs = Long.parseLong(validAfterRaw.trim());
                            if (issuedAt == null || !issuedAt.isAfter(Instant.ofEpochMilli(validAfterEpochMs))) {
                                recordOutcome("revoked");
                                return Status.REVOKED;
                            }
                        } catch (NumberFormatException ignored) {
                            recordOutcome("revoked");
                            return Status.REVOKED;
                        }
                    }
                    recordOutcome("valid");
                    return Status.VALID;
                })
                .onErrorResume(ex -> {
                    log.error("Gateway Redis revocation check failed (failClosed={}): {}", failClosed, ex.getMessage());
                    recordOutcome("error");
                    return Mono.just(failClosed ? Status.INFRA_UNAVAILABLE : Status.VALID);
                });
    }

    private void recordOutcome(String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.revocation.checks")
                    .tag("service", "gateway-service")
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
