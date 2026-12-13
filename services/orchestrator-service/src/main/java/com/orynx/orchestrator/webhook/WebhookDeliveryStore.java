package com.orynx.orchestrator.webhook;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL-native durable store for webhook delivery claiming, bounded crash recovery,
 * and fenced status transitions across multiple orchestrator instances.
 * Mirrors FormSubmissionStore exactly.
 */
@Repository
@RequiredArgsConstructor
public class WebhookDeliveryStore {

    public record WebhookDeliveryRecord(
            Long id,
            Long triggerId,
            String deliveryId,
            String payloadJson,
            int attemptCount,
            int maxAttempts
    ) {}

    public record DeliveryState(WebhookDeliveryStatus status, Long executionId) {}

    private static final String EXHAUST_EXPIRED_CLAIMS_SQL = """
            WITH exhausted AS (
                SELECT d.id
                FROM webhook_deliveries d
                WHERE d.status = 'CLAIMED'
                  AND d.locked_until <= :now
                  AND d.attempt_count >= d.max_attempts
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE webhook_deliveries target
            SET status = 'FAILED',
                failure_reason = COALESCE(NULLIF(target.failure_reason, ''), 'Worker lease expired and max attempts exhausted'),
                locked_by = NULL,
                locked_until = NULL,
                updated_at = :now
            FROM exhausted
            WHERE target.id = exhausted.id
            """;

    private static final String CLAIM_SQL = """
            WITH eligible AS (
                SELECT d.id
                FROM webhook_deliveries d
                WHERE (
                    (d.status = 'ACCEPTED' AND d.next_attempt_at <= :now AND d.attempt_count < d.max_attempts)
                    OR (d.status = 'CLAIMED' AND d.locked_until <= :now AND d.attempt_count < d.max_attempts)
                )
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE webhook_deliveries target
            SET status = 'CLAIMED',
                attempt_count = target.attempt_count + 1,
                locked_by = :workerId,
                locked_until = :leaseUntil,
                updated_at = :now
            FROM eligible
            WHERE target.id = eligible.id
            RETURNING target.*
            """;

    private static final String CLAIM_BY_ID_SQL = """
            WITH eligible AS (
                SELECT d.id
                FROM webhook_deliveries d
                WHERE d.id = :id
                  AND (
                      (d.status = 'ACCEPTED' AND d.next_attempt_at <= :now AND d.attempt_count < d.max_attempts)
                      OR (d.status = 'CLAIMED' AND d.locked_until <= :now AND d.attempt_count < d.max_attempts)
                  )
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE webhook_deliveries target
            SET status = 'CLAIMED',
                attempt_count = target.attempt_count + 1,
                locked_by = :workerId,
                locked_until = :leaseUntil,
                updated_at = :now
            FROM eligible
            WHERE target.id = eligible.id
            RETURNING target.*
            """;

    private static final String MARK_DISPATCHED_SQL = """
            UPDATE webhook_deliveries
            SET status = 'DISPATCHED',
                execution_id = :executionId,
                failure_reason = NULL,
                dispatched_at = :now,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String MARK_RETRY_WAIT_SQL = """
            UPDATE webhook_deliveries
            SET status = 'ACCEPTED',
                attempt_count = :attemptCount,
                next_attempt_at = :nextAttemptAt,
                failure_reason = :failureReason,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String MARK_FAILED_SQL = """
            UPDATE webhook_deliveries
            SET status = 'FAILED',
                attempt_count = :attemptCount,
                failure_reason = :failureReason,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String FIND_STATE_SQL = """
            SELECT status, execution_id
            FROM webhook_deliveries
            WHERE id = :id
            """;

    private static final RowMapper<WebhookDeliveryRecord> ROW_MAPPER = (rs, rowNum) -> mapRow(rs);

    private final NamedParameterJdbcTemplate jdbcTemplate;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<WebhookDeliveryRecord> claimBatch(String workerId, int batchSize, long leaseSeconds) {
        Instant now = Instant.now();
        Instant leaseUntil = now.plusSeconds(Math.max(1L, leaseSeconds));
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("workerId", workerId)
                .addValue("batchSize", Math.max(1, batchSize));
        jdbcTemplate.update(EXHAUST_EXPIRED_CLAIMS_SQL, params);
        return jdbcTemplate.query(CLAIM_SQL, params, ROW_MAPPER);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<WebhookDeliveryRecord> claimById(long id, String workerId, long leaseSeconds) {
        Instant now = Instant.now();
        Instant leaseUntil = now.plusSeconds(Math.max(1L, leaseSeconds));
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("now", Timestamp.from(now))
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("workerId", workerId);
        List<WebhookDeliveryRecord> results = jdbcTemplate.query(CLAIM_BY_ID_SQL, params, ROW_MAPPER);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<DeliveryState> findState(long id) {
        List<DeliveryState> results = jdbcTemplate.query(
                FIND_STATE_SQL,
                new MapSqlParameterSource().addValue("id", id),
                (rs, rowNum) -> {
                    long rawExecutionId = rs.getLong("execution_id");
                    Long executionId = rs.wasNull() ? null : rawExecutionId;
                    return new DeliveryState(
                            WebhookDeliveryStatus.valueOf(rs.getString("status")),
                            executionId
                    );
                }
        );
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markDispatched(long id, String workerId, long executionId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("executionId", executionId)
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_DISPATCHED_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRetryWait(long id, String workerId, int attemptCount, Instant nextAttemptAt, String failureReason) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .addValue("failureReason", sanitizeReason(failureReason))
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_RETRY_WAIT_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markFailed(long id, String workerId, int attemptCount, String failureReason) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("failureReason", sanitizeReason(failureReason))
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_FAILED_SQL, params) > 0;
    }

    private static WebhookDeliveryRecord mapRow(ResultSet rs) throws SQLException {
        return new WebhookDeliveryRecord(
                rs.getLong("id"),
                rs.getLong("trigger_id"),
                rs.getString("delivery_id"),
                rs.getString("payload_json"),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts")
        );
    }

    private static String sanitizeReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Workflow dispatch failed";
        }
        String sanitized = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return sanitized.length() > 500 ? sanitized.substring(0, 500) : sanitized;
    }
}