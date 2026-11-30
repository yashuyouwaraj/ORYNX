package com.orynx.orchestrator.common.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Step 39: Redis-backed distributed JWT revocation checker for orchestrator-service.
 * Fail-closed by default when Redis is unavailable.
 */
@Service
@Slf4j
public class OrchestratorRedisRevocationService {

    public enum Status {
        VALID,
        REVOKED,
        INFRA_UNAVAILABLE
    }

    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final boolean failClosed;
    private final String keyPrefix;

    @Autowired
    public OrchestratorRedisRevocationService(
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.jwt.revocation.enabled:true}") boolean enabled,
            @Value("${orynx.jwt.revocation.fail-closed:true}") boolean failClosed,
            @Value("${orynx.jwt.revocation.redis-key-prefix:orynx:auth:revoked:}") String keyPrefix
    ) {
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.failClosed = failClosed;
        this.keyPrefix = (keyPrefix != null && !keyPrefix.isBlank()) ? keyPrefix : "orynx:auth:revoked:";
    }

    public Status checkRevocation(String jti, Long userId, Instant issuedAt) {
        if (!enabled) {
            return Status.VALID;
        }
        if (redisTemplate == null) {
            recordOutcome("error");
            return failClosed ? Status.INFRA_UNAVAILABLE : Status.VALID;
        }
        try {
            if (jti != null && !jti.isBlank()) {
                String jtiKey = keyPrefix + "jti:" + sha256Hex(jti.trim());
                if (Boolean.TRUE.equals(redisTemplate.hasKey(jtiKey))) {
                    recordOutcome("revoked");
                    return Status.REVOKED;
                }
            }
            if (userId != null) {
                String validAfterRaw = redisTemplate.opsForValue().get(keyPrefix + "user:" + userId + ":valid_after");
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
            }
            recordOutcome("valid");
            return Status.VALID;
        } catch (RuntimeException ex) {
            log.error("Orchestrator Redis revocation check failed (failClosed={}): {}", failClosed, ex.getMessage());
            recordOutcome("error");
            return failClosed ? Status.INFRA_UNAVAILABLE : Status.VALID;
        }
    }

    private void recordOutcome(String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.revocation.checks")
                    .tag("service", "orchestrator-service")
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
