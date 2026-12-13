package com.orynx.orchestrator.schedule;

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
 * PostgreSQL-native store for schedule execution dispatch recovery.
 * Handles expired CLAIMED lease recovery with fenced updates.
 */
@Repository
@RequiredArgsConstructor
public class ScheduleExecutionStore {

    public record RecoveredExecution(
            Long id,
            Long scheduleId,
            Long workflowId,
            Long scheduledFireAt,
            Long scheduleGeneration,
            Long resolvedVersionId,
            Integer resolvedVersionNumber,
            int attemptCount,
            int maxAttempts,
            String dispatchClaimToken
    ) {}

    private static final String RECOVER_EXPIRED_CLAIMS_SQL = """
            WITH recovered AS (
                SELECT se.id
                FROM schedule_executions se
                WHERE se.dispatch_status = 'CLAIMED'
                  AND (se.dispatch_lease_until IS NULL OR se.dispatch_lease_until <= :nowMs)
                ORDER BY se.id ASC
                LIMIT :batchSize
                FOR UPDATE OF se SKIP LOCKED
            )
            UPDATE schedule_executions target
            SET attempt_count = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts THEN target.max_attempts
                    ELSE target.attempt_count + 1
                END,
                dispatch_claim_token = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts THEN NULL
                    ELSE :newToken
                END,
                claim_instance_id = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts THEN NULL
                    ELSE :workerId
                END,
                dispatch_lease_until = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts THEN NULL
                    ELSE :newLeaseUntil
                END,
                dispatch_status = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts THEN 'FAILED'
                    ELSE 'CLAIMED'
                END,
                failure_reason = CASE
                    WHEN (target.attempt_count + 1) >= target.max_attempts
                         AND (target.failure_reason IS NULL OR target.failure_reason = '')
                    THEN 'Worker lease expired and max attempts exhausted'
                    ELSE target.failure_reason
                END
            FROM recovered
            WHERE target.id = recovered.id
            RETURNING target.*
            """;

    private static final String FENCE_FINALIZE_SQL = """
            UPDATE schedule_executions
            SET dispatch_status = :status,
                execution_id = :executionId,
                failure_reason = CASE WHEN :status = 'DISPATCHED' THEN NULL ELSE :failureReason END,
                dispatch_claim_token = NULL,
                dispatch_lease_until = NULL,
                claim_instance_id = NULL
            WHERE id = :id
              AND dispatch_status = 'CLAIMED'
              AND dispatch_claim_token = :token
            """;

    private static final String FENCE_RETRY_SQL = """
            UPDATE schedule_executions
            SET attempt_count = :attemptCount,
                dispatch_lease_until = :leaseUntilMs,
                failure_reason = :failureReason
            WHERE id = :id
              AND dispatch_status = 'CLAIMED'
              AND dispatch_claim_token = :token
            """;

    private static final String FENCE_FAIL_SQL = """
            UPDATE schedule_executions
            SET dispatch_status = 'FAILED',
                attempt_count = :attemptCount,
                failure_reason = :failureReason,
                dispatch_claim_token = NULL,
                dispatch_lease_until = NULL,
                claim_instance_id = NULL
            WHERE id = :id
              AND dispatch_status = 'CLAIMED'
              AND dispatch_claim_token = :token
            """;

    private static final String ADVANCE_NEXT_FIRE_SQL = """
            UPDATE workflow_schedules
            SET next_fire_at = :nextFireAt,
                last_fire_at = GREATEST(COALESCE(last_fire_at, 0), :expectedFireAt),
                updated_at = :nowMs
            WHERE id = :scheduleId
              AND next_fire_at = :expectedFireAt
            """;

    private static final RowMapper<RecoveredExecution> ROW_MAPPER = (rs, rowNum) -> mapRow(rs);

    private final NamedParameterJdbcTemplate jdbcTemplate;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<RecoveredExecution> recoverExpiredClaims(
            long nowMs,
            String workerId,
            int batchSize,
            long leaseMs,
            int maxAttempts
    ) {
        String newToken = java.util.UUID.randomUUID().toString();
        long newLeaseUntil = nowMs + leaseMs;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("nowMs", nowMs)
                .addValue("batchSize", Math.max(1, batchSize))
                .addValue("workerId", workerId)
                .addValue("newToken", newToken)
                .addValue("newLeaseUntil", newLeaseUntil);
        return jdbcTemplate.query(RECOVER_EXPIRED_CLAIMS_SQL, params, ROW_MAPPER);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean fenceFinalize(
            long id,
            String token,
            ScheduleDispatchStatus expectedStatus,
            Long executionId,
            String failureReason
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("token", token)
                .addValue("status", expectedStatus.name())
                .addValue("executionId", executionId)
                .addValue("failureReason", sanitizeReason(failureReason));
        return jdbcTemplate.update(FENCE_FINALIZE_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean fenceRetry(
            long id,
            String token,
            int attemptCount,
            long leaseUntilMs,
            String reason
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("token", token)
                .addValue("attemptCount", attemptCount)
                .addValue("leaseUntilMs", leaseUntilMs)
                .addValue("failureReason", sanitizeReason(reason));
        return jdbcTemplate.update(FENCE_RETRY_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean fenceFail(
            long id,
            String token,
            int attemptCount,
            String reason
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("token", token)
                .addValue("attemptCount", attemptCount)
                .addValue("failureReason", sanitizeReason(reason));
        return jdbcTemplate.update(FENCE_FAIL_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean advanceNextFireIfCurrent(
            long scheduleId,
            long expectedFireAt,
            long nextFireAt,
            long nowMs
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("scheduleId", scheduleId)
                .addValue("expectedFireAt", expectedFireAt)
                .addValue("nextFireAt", nextFireAt)
                .addValue("nowMs", nowMs);
        return jdbcTemplate.update(ADVANCE_NEXT_FIRE_SQL, params) > 0;
    }

    private static RecoveredExecution mapRow(ResultSet rs) throws SQLException {
        long execRaw = rs.getLong("execution_id");
        Long executionId = rs.wasNull() ? null : execRaw;
        Long resolvedVerIdRaw = rs.getLong("resolved_version_id");
        Long resolvedVerId = rs.wasNull() ? null : resolvedVerIdRaw;
        Integer resolvedVerNumRaw = rs.getInt("resolved_version_number");
        Integer resolvedVerNum = rs.wasNull() ? null : resolvedVerNumRaw;
        return new RecoveredExecution(
                rs.getLong("id"),
                rs.getLong("schedule_id"),
                rs.getLong("workflow_id"),
                rs.getLong("scheduled_fire_at"),
                rs.getLong("schedule_generation"),
                resolvedVerId,
                resolvedVerNum,
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                rs.getString("dispatch_claim_token")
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