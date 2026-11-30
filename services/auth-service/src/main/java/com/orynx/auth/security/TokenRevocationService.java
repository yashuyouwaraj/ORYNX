package com.orynx.auth.security;

import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * Step 36: Durable, PostgreSQL-backed JWT revocation service supporting:
 * <ul>
 *   <li>Single-token logout revocation via {@code auth_revoked_tokens(jti, expires_at)}</li>
 *   <li>Per-user full session revocation via {@code users.tokens_valid_after} without impacting other users</li>
 * </ul>
 * Fail-closed: database lookup failures deny token acceptance rather than bypassing revocation.
 */
@Service
@Slf4j
public class TokenRevocationService {

    private final AuthRevokedTokenRepository revokedTokenRepository;
    private final UserRepository userRepository;
    private final AuthSecurityMetrics metrics;
    private final Clock clock;
    private final JdbcTemplate jdbcTemplate;
    private StringRedisTemplate redisTemplate;
    private AuthSecurityProperties securityProperties = new AuthSecurityProperties();
    private long jwtExpirationMs = 3_600_000L;

    @Autowired(required = false)
    public void setRedisTemplate(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Autowired(required = false)
    public void setSecurityProperties(AuthSecurityProperties securityProperties) {
        if (securityProperties != null) {
            this.securityProperties = securityProperties;
        }
    }

    @org.springframework.beans.factory.annotation.Value("${jwt.expiration:3600000}")
    public void setJwtExpirationMs(long jwtExpirationMs) {
        if (jwtExpirationMs > 0) {
            this.jwtExpirationMs = jwtExpirationMs;
        }
    }

    @Autowired
    public TokenRevocationService(
            AuthRevokedTokenRepository revokedTokenRepository,
            UserRepository userRepository,
            @Autowired(required = false) AuthSecurityMetrics metrics,
            @Autowired(required = false) JdbcTemplate jdbcTemplate
    ) {
        this(revokedTokenRepository, userRepository, metrics, Clock.systemUTC(), jdbcTemplate);
    }

    public TokenRevocationService(
            AuthRevokedTokenRepository revokedTokenRepository,
            UserRepository userRepository,
            AuthSecurityMetrics metrics,
            Clock clock
    ) {
        this(revokedTokenRepository, userRepository, metrics, clock, null);
    }

    public TokenRevocationService(
            AuthRevokedTokenRepository revokedTokenRepository,
            UserRepository userRepository,
            AuthSecurityMetrics metrics,
            Clock clock,
            JdbcTemplate jdbcTemplate
    ) {
        this.revokedTokenRepository = revokedTokenRepository;
        this.userRepository = userRepository;
        this.metrics = metrics;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public void revokeSingleToken(String jti, Long userId, Instant expiresAt, String reason) {
        if (jti == null || jti.isBlank()) {
            throw new IllegalArgumentException("Token missing jti claim cannot be individually revoked");
        }
        Instant now = clock.instant();
        Instant safeExpiry = (expiresAt != null && expiresAt.isAfter(now)) ? expiresAt : now.plusSeconds(60);
        String safeReason = reason != null && reason.length() > 128 ? reason.substring(0, 128) : reason;
        String finalReason = safeReason != null ? safeReason : "USER_LOGOUT";
        String trimmedJti = jti.trim();

        // Idempotent race-safe insert for concurrent duplicate logout requests
        if (jdbcTemplate != null) {
            jdbcTemplate.update(
                    """
                    INSERT INTO auth_revoked_tokens (jti, user_id, revoked_at, expires_at, reason)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (jti) DO NOTHING
                    """,
                    trimmedJti,
                    userId,
                    Timestamp.from(now),
                    Timestamp.from(safeExpiry),
                    finalReason
            );
        } else {
            AuthRevokedToken record = AuthRevokedToken.builder()
                    .jti(trimmedJti)
                    .userId(userId)
                    .revokedAt(now)
                    .expiresAt(safeExpiry)
                    .reason(finalReason)
                    .build();
            revokedTokenRepository.saveAndFlush(record);
        }
        if (metrics != null) {
            metrics.recordTokenRevoked("single");
        }
        publishJtiRevocationToRedis(trimmedJti, now, safeExpiry);
        log.info("Revoked single JWT for userId={} (reason={})", userId, finalReason);
    }

    @Transactional
    public Instant revokeAllUserTokens(Long targetUserId, String initiatedBy, String reason) {
        User user = userRepository.findById(targetUserId)
                .orElseThrow(() -> new AuthSecurityExceptions.UserNotFoundException("User not found: " + targetUserId));
        Instant now = clock.instant();
        user.setTokensValidAfter(now);
        userRepository.saveAndFlush(user);
        if (metrics != null) {
            metrics.recordTokenRevoked("user_all");
        }
        publishUserValidAfterToRedis(targetUserId, now);
        log.info("Revoked all prior JWTs for userId={} by actor={} (reason={})", targetUserId, initiatedBy, reason);
        return now;
    }

    public void publishUserValidAfterToRedis(Long userId, Instant validAfter) {
        if (userId == null || validAfter == null || !isRedisRevocationActive()) {
            return;
        }
        AuthSecurityProperties.Revocation revCfg = securityProperties.getRevocation();
        long minTtlFromJwt = (jwtExpirationMs / 1000L)
                + Math.max(0L, securityProperties.getJwt().getClockSkewSeconds())
                + 60L;
        long ttlSeconds = Math.max(60L, Math.max(revCfg.getUserValidAfterTtlSeconds(), minTtlFromJwt));
        String key = revCfg.getRedisKeyPrefix() + "user:" + userId + ":valid_after";
        try {
            redisTemplate.opsForValue().set(
                    key,
                    Long.toString(validAfter.toEpochMilli()),
                    Duration.ofSeconds(ttlSeconds)
            );
            if (metrics != null) {
                metrics.recordRevocationRedisOperation("write_ok");
            }
        } catch (RuntimeException ex) {
            handleRedisRevocationWriteFailure(ex);
        }
    }

    private void publishJtiRevocationToRedis(String jti, Instant now, Instant expiresAt) {
        if (!isRedisRevocationActive()) {
            return;
        }
        AuthSecurityProperties.Revocation revCfg = securityProperties.getRevocation();
        long ttlSeconds = Math.max(1L, Duration.between(now, expiresAt).getSeconds());
        String key = revCfg.getRedisKeyPrefix() + "jti:" + sha256Hex(jti);
        try {
            redisTemplate.opsForValue().set(key, "1", Duration.ofSeconds(ttlSeconds));
            if (metrics != null) {
                metrics.recordRevocationRedisOperation("write_ok");
            }
        } catch (RuntimeException ex) {
            handleRedisRevocationWriteFailure(ex);
        }
    }

    private boolean isRedisRevocationActive() {
        return redisTemplate != null && securityProperties != null && securityProperties.getRevocation().isRedisEnabled();
    }

    private void handleRedisRevocationWriteFailure(RuntimeException ex) {
        if (metrics != null) {
            metrics.recordRevocationRedisOperation("write_error");
            metrics.recordSecurityInfraError("redis_revocation");
        }
        log.error("Failed to propagate JWT revocation to Redis: {}", ex.getMessage());
        if (securityProperties.getRevocation().isRedisFailClosed()) {
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException(
                    "Distributed token revocation temporarily unavailable", ex
            );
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

    @Transactional(readOnly = true)
    public boolean isTokenRevoked(String jti, Long userId, Instant issuedAt) {
        return isTokenRevoked(jti, userId, null, issuedAt);
    }

    @Transactional(readOnly = true)
    public boolean isTokenRevoked(String jti, Long userId, String email, Instant issuedAt) {
        Instant now = clock.instant();
        try {
            if (jti != null && !jti.isBlank() && revokedTokenRepository.existsByJtiAndExpiresAtAfter(jti.trim(), now)) {
                return true;
            }
            Optional<User> userOpt = Optional.empty();
            if (userId != null) {
                userOpt = userRepository.findById(userId);
            } else if (email != null && !email.isBlank()) {
                userOpt = userRepository.findByEmail(email.trim().toLowerCase(Locale.ROOT));
            }
            if (userId != null || (email != null && !email.isBlank())) {
                if (userOpt.isEmpty() || !userOpt.get().isEnabled()) {
                    return true;
                }
                Instant validAfter = userOpt.get().getTokensValidAfter();
                if (validAfter != null) {
                    // Tokens issued at or before validAfter (or missing iat) are revoked
                    if (issuedAt == null || !issuedAt.isAfter(validAfter)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (DataAccessException ex) {
            if (metrics != null) {
                metrics.recordSecurityInfraError("revocation");
            }
            log.error("Token revocation check failed (fail-closed): {}", ex.getMessage());
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException(
                    "Token verification temporarily unavailable", ex
            );
        }
    }

    @Scheduled(fixedDelayString = "${orynx.auth.revocation.cleanup-interval-ms:300000}")
    @Transactional
    public int purgeExpiredRevocations() {
        try {
            return revokedTokenRepository.deleteExpired(clock.instant());
        } catch (DataAccessException ex) {
            log.warn("Failed to purge expired revoked tokens: {}", ex.getMessage());
            return 0;
        }
    }

    /**
     * Step 39 (S39-AUD-01): Periodically reconciles active single-token revocations from PostgreSQL
     * into Redis so Redis restarts/evictions cannot silently re-enable revoked tokens.
     */
    @Scheduled(fixedDelayString = "${orynx.auth.revocation.reconcile-interval-ms:60000}")
    @Transactional(readOnly = true)
    public int reconcileActiveRevocationsToRedis() {
        if (!isRedisRevocationActive()) {
            return 0;
        }
        Instant now = clock.instant();
        try {
            var active = revokedTokenRepository.findByExpiresAtAfter(now);
            int synced = 0;
            for (AuthRevokedToken token : active) {
                if (token.getJti() != null && token.getExpiresAt() != null && token.getExpiresAt().isAfter(now)) {
                    long ttlSeconds = Math.max(1L, Duration.between(now, token.getExpiresAt()).getSeconds());
                    String key = securityProperties.getRevocation().getRedisKeyPrefix()
                            + "jti:" + sha256Hex(token.getJti().trim());
                    redisTemplate.opsForValue().set(key, "1", Duration.ofSeconds(ttlSeconds));
                    synced++;
                }
            }
            return synced;
        } catch (RuntimeException ex) {
            log.warn("Failed to reconcile active revocations to Redis: {}", ex.getMessage());
            return 0;
        }
    }
}
