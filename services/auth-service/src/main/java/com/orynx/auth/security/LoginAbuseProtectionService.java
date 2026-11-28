package com.orynx.auth.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Step 36: Distributed, PostgreSQL-backed authentication abuse protection.
 *
 * <p>Uses atomic row-locked PostgreSQL state keyed by SHA-256 hash of normalized email
 * and client IP so multiple auth-service instances share consistent brute-force counters
 * with progressive exponential lockout and bounded TTL expiration.
 *
 * <p>Fail-closed: if the backing database is unavailable, throws
 * {@link AuthSecurityExceptions.AuthInfrastructureUnavailableException} rather than
 * silently bypassing brute-force protection.
 */
@Service
@Slf4j
public class LoginAbuseProtectionService {

    private final JdbcTemplate jdbcTemplate;
    private final AuthSecurityProperties properties;
    private final AuthSecurityMetrics metrics;
    private final Clock clock;

    @Autowired
    public LoginAbuseProtectionService(
            JdbcTemplate jdbcTemplate,
            AuthSecurityProperties properties,
            @Autowired(required = false) AuthSecurityMetrics metrics
    ) {
        this(jdbcTemplate, properties, metrics, Clock.systemUTC());
    }

    public LoginAbuseProtectionService(
            JdbcTemplate jdbcTemplate,
            AuthSecurityProperties properties,
            AuthSecurityMetrics metrics,
            Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties != null ? properties : new AuthSecurityProperties();
        this.metrics = metrics;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void checkAllowed(String normalizedEmail, String clientIp) {
        if (!properties.getAbuse().isEnabled()) {
            return;
        }
        Instant now = clock.instant();
        try {
            long maxWait = 0L;
            if (normalizedEmail != null && !normalizedEmail.isBlank()) {
                maxWait = Math.max(maxWait, remainingLockoutSeconds(hashSubject("EMAIL", normalizedEmail), now));
            }
            if (clientIp != null && !clientIp.isBlank()) {
                maxWait = Math.max(maxWait, remainingLockoutSeconds(hashSubject("IP", clientIp), now));
            }
            if (maxWait > 0L) {
                if (metrics != null) {
                    metrics.recordLoginAttempt("throttled");
                }
                throw new AuthSecurityExceptions.LoginThrottledException(maxWait);
            }
        } catch (AuthSecurityExceptions.LoginThrottledException ex) {
            throw ex;
        } catch (DataAccessException ex) {
            if (metrics != null) {
                metrics.recordSecurityInfraError("abuse_protection");
            }
            log.error("Login abuse protection store unavailable (fail-closed): {}", ex.getMessage());
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException(
                    "Authentication service temporarily unavailable", ex
            );
        }
    }

    @Transactional
    public void recordFailure(String normalizedEmail, String clientIp) {
        if (!properties.getAbuse().isEnabled()) {
            return;
        }
        Instant now = clock.instant();
        try {
            if (normalizedEmail != null && !normalizedEmail.isBlank()) {
                incrementSubject(
                        hashSubject("EMAIL", normalizedEmail),
                        "EMAIL",
                        properties.getAbuse().getMaxFailedAttempts(),
                        now
                );
            }
            if (clientIp != null && !clientIp.isBlank()) {
                incrementSubject(
                        hashSubject("IP", clientIp),
                        "IP",
                        properties.getAbuse().getIpMaxFailedAttempts(),
                        now
                );
            }
        } catch (DataAccessException ex) {
            if (metrics != null) {
                metrics.recordSecurityInfraError("abuse_protection");
            }
            log.error("Failed to persist login failure counter (fail-closed): {}", ex.getMessage());
            throw new AuthSecurityExceptions.AuthInfrastructureUnavailableException(
                    "Authentication service temporarily unavailable", ex
            );
        }
    }

    @Transactional
    public void recordSuccess(String normalizedEmail) {
        if (!properties.getAbuse().isEnabled() || normalizedEmail == null || normalizedEmail.isBlank()) {
            return;
        }
        try {
            jdbcTemplate.update(
                    "DELETE FROM auth_login_attempts WHERE subject_hash = ?",
                    hashSubject("EMAIL", normalizedEmail)
            );
        } catch (DataAccessException ex) {
            log.warn("Failed to clear login attempt state after successful authentication: {}", ex.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${orynx.auth.abuse.cleanup-interval-ms:300000}")
    @Transactional
    public int purgeExpiredAttempts() {
        try {
            return jdbcTemplate.update(
                    "DELETE FROM auth_login_attempts WHERE expires_at <= ?",
                    Timestamp.from(clock.instant())
            );
        } catch (DataAccessException ex) {
            log.warn("Failed to purge expired login attempt records: {}", ex.getMessage());
            return 0;
        }
    }

    private long remainingLockoutSeconds(String subjectHash, Instant now) {
        List<Timestamp> rows = jdbcTemplate.query(
                "SELECT locked_until FROM auth_login_attempts WHERE subject_hash = ? AND locked_until > ?",
                (rs, rowNum) -> rs.getTimestamp(1),
                subjectHash,
                Timestamp.from(now)
        );
        if (rows.isEmpty() || rows.get(0) == null) {
            return 0L;
        }
        long millis = Duration.between(now, rows.get(0).toInstant()).toMillis();
        return millis > 0 ? Math.max(1L, (millis + 999L) / 1000L) : 0L;
    }

    private void incrementSubject(String subjectHash, String subjectType, int threshold, Instant now) {
        long windowSec = Math.max(60L, properties.getAbuse().getWindowSeconds());
        long baseLockSec = Math.max(5L, properties.getAbuse().getBaseLockoutSeconds());
        long maxLockSec = Math.max(baseLockSec, properties.getAbuse().getMaxLockoutSeconds());
        int safeThreshold = Math.max(1, threshold);

        // Atomic insert-or-lock to prevent concurrent login bursts bypassing the threshold
        jdbcTemplate.update(
                """
                INSERT INTO auth_login_attempts
                    (subject_hash, subject_type, failed_count, first_failed_at, last_failed_at, locked_until, expires_at)
                VALUES (?, ?, 0, ?, ?, NULL, ?)
                ON CONFLICT (subject_hash) DO NOTHING
                """,
                subjectHash,
                subjectType,
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now.plusSeconds(windowSec))
        );

        AttemptRow row = jdbcTemplate.queryForObject(
                """
                SELECT failed_count, first_failed_at
                FROM auth_login_attempts
                WHERE subject_hash = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new AttemptRow(rs.getInt(1), rs.getTimestamp(2).toInstant()),
                subjectHash
        );

        int nextCount;
        Instant firstFailed;
        if (row == null || row.firstFailedAt().plusSeconds(windowSec).isBefore(now)) {
            nextCount = 1;
            firstFailed = now;
        } else {
            nextCount = row.failedCount() + 1;
            firstFailed = row.firstFailedAt();
        }

        Instant lockedUntil = null;
        long ttlSec = windowSec;
        if (nextCount >= safeThreshold) {
            int exponent = Math.min(10, nextCount - safeThreshold);
            long lockoutSec = Math.min(maxLockSec, baseLockSec * (1L << exponent));
            lockedUntil = now.plusSeconds(lockoutSec);
            ttlSec = Math.max(windowSec, lockoutSec);
        }

        jdbcTemplate.update(
                """
                UPDATE auth_login_attempts
                SET failed_count = ?,
                    first_failed_at = ?,
                    last_failed_at = ?,
                    locked_until = ?,
                    expires_at = ?
                WHERE subject_hash = ?
                """,
                nextCount,
                Timestamp.from(firstFailed),
                Timestamp.from(now),
                lockedUntil != null ? Timestamp.from(lockedUntil) : null,
                Timestamp.from(now.plusSeconds(ttlSec)),
                subjectHash
        );
    }

    public static String hashSubject(String prefix, String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String normalized = prefix + ":" + value.trim().toLowerCase(Locale.ROOT);
            byte[] hash = digest.digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record AttemptRow(int failedCount, Instant firstFailedAt) {}
}
