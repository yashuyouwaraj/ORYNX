package com.orynx.orchestrator.form;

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

/**
 * PostgreSQL-native durable store for form submission claiming, bounded crash recovery,
 * and fenced status transitions across multiple orchestrator instances.
 */
@Repository
@RequiredArgsConstructor
public class FormSubmissionStore {

    public record FormSubmissionRecord(
            Long id,
            Long formTriggerId,
            String submissionKey,
            String payloadJson,
            FormSubmissionStatus status,
            int attemptCount,
            int maxAttempts,
            Long executionId
    ) {}

    private static final String EXHAUST_EXPIRED_CLAIMS_SQL = """
            WITH exhausted AS (
                SELECT s.id
                FROM form_submissions s
                WHERE s.status = 'CLAIMED'
                  AND s.locked_until <= :now
                  AND (s.attempt_count + 1) >= s.max_attempts
                ORDER BY s.id ASC
                LIMIT :batchSize
                FOR UPDATE OF s SKIP LOCKED
            )
            UPDATE form_submissions target
            SET status = 'FAILED',
                attempt_count = target.attempt_count + 1,
                failure_reason = COALESCE(NULLIF(target.failure_reason, ''), 'Worker lease expired and max attempts exhausted'),
                locked_by = NULL,
                locked_until = NULL,
                updated_at = :now
            FROM exhausted
            WHERE target.id = exhausted.id
            """;

    private static final String CLAIM_SQL = """
            WITH eligible AS (
                SELECT s.id
                FROM form_submissions s
                WHERE (
                    (s.status IN ('PENDING', 'RETRY_WAIT') AND s.next_attempt_at <= :now)
                    OR (s.status = 'CLAIMED' AND s.locked_until <= :now AND (s.attempt_count + 1) < s.max_attempts)
                )
                ORDER BY s.id ASC
                LIMIT :batchSize
                FOR UPDATE OF s SKIP LOCKED
            )
            UPDATE form_submissions target
            SET status = 'CLAIMED',
                attempt_count = CASE
                    WHEN target.status = 'CLAIMED' THEN target.attempt_count + 1
                    ELSE target.attempt_count
                END,
                locked_by = :workerId,
                locked_until = :leaseUntil,
                updated_at = :now
            FROM eligible
            WHERE target.id = eligible.id
            RETURNING target.*
            """;

    private static final String MARK_DISPATCHED_SQL = """
            UPDATE form_submissions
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
            UPDATE form_submissions
            SET status = 'RETRY_WAIT',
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
            UPDATE form_submissions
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

    private static final RowMapper<FormSubmissionRecord> ROW_MAPPER = (rs, rowNum) -> mapRow(rs);

    private final NamedParameterJdbcTemplate jdbcTemplate;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<FormSubmissionRecord> claimBatch(String workerId, int batchSize, long leaseSeconds) {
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

    private static FormSubmissionRecord mapRow(ResultSet rs) throws SQLException {
        long execRaw = rs.getLong("execution_id");
        Long executionId = rs.wasNull() ? null : execRaw;
        return new FormSubmissionRecord(
                rs.getLong("id"),
                rs.getLong("form_trigger_id"),
                rs.getString("submission_key"),
                rs.getString("payload_json"),
                FormSubmissionStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                executionId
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
