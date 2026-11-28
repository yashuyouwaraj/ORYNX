package com.orynx.auth.security;

import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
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
        log.info("Revoked all prior JWTs for userId={} by actor={} (reason={})", targetUserId, initiatedBy, reason);
        return now;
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
}
