package com.orynx.orchestrator.chain;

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
 * PostgreSQL-native durable store for workflow-to-workflow chain dispatches.
 * Enqueues within the caller's completion transaction and uses short REQUIRES_NEW
 * transactions with FOR UPDATE SKIP LOCKED + fenced lease updates across workers.
 */
@Repository
@RequiredArgsConstructor
public class WorkflowChainStore {

    private static final String ENQUEUE_SQL = """
            INSERT INTO workflow_chain_dispatches (
                parent_workflow_id,
                parent_execution_id,
                child_workflow_id,
                user_id,
                idempotency_key,
                parent_version_number,
                parent_completed_at,
                chain_depth,
                status,
                max_attempts,
                last_error
            ) VALUES (
                :parentWorkflowId,
                :parentExecutionId,
                :childWorkflowId,
                :userId,
                :idempotencyKey,
                :parentVersionNumber,
                :parentCompletedAt,
                :chainDepth,
                :status,
                :maxAttempts,
                :lastError
            )
            ON CONFLICT (parent_execution_id, child_workflow_id) DO NOTHING
            """;

    private static final String EXHAUST_EXPIRED_CLAIMS_SQL = """
            WITH exhausted AS (
                SELECT d.id
                FROM workflow_chain_dispatches d
                WHERE d.status = 'CLAIMED'
                  AND d.locked_until <= :now
                  AND (d.attempt_count + 1) >= d.max_attempts
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE workflow_chain_dispatches target
            SET status = 'FAILED',
                attempt_count = target.attempt_count + 1,
                last_error = COALESCE(NULLIF(target.last_error, ''), 'Worker lease expired and max attempts exhausted'),
                locked_by = NULL,
                locked_until = NULL,
                updated_at = :now
            FROM exhausted
            WHERE target.id = exhausted.id
            """;

    private static final String CLAIM_SQL = """
            WITH eligible AS (
                SELECT d.id
                FROM workflow_chain_dispatches d
                WHERE (
                    (d.status IN ('PENDING', 'RETRY_WAIT') AND d.next_attempt_at <= :now)
                    OR (d.status = 'CLAIMED' AND d.locked_until <= :now AND (d.attempt_count + 1) < d.max_attempts)
                )
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE workflow_chain_dispatches target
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
            UPDATE workflow_chain_dispatches
            SET status = 'DISPATCHED',
                child_execution_id = :childExecutionId,
                dispatched_at = :now,
                updated_at = :now,
                last_error = NULL,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String MARK_RETRY_WAIT_SQL = """
            UPDATE workflow_chain_dispatches
            SET status = 'RETRY_WAIT',
                attempt_count = :attemptCount,
                next_attempt_at = :nextAttemptAt,
                last_error = :lastError,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String MARK_FAILED_SQL = """
            UPDATE workflow_chain_dispatches
            SET status = 'FAILED',
                attempt_count = :attemptCount,
                last_error = :lastError,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final String MARK_SKIPPED_SQL = """
            UPDATE workflow_chain_dispatches
            SET status = 'SKIPPED',
                last_error = :lastError,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :workerId
            """;

    private static final RowMapper<WorkflowChainDispatch> ROW_MAPPER = (rs, rowNum) -> mapRow(rs);

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public int enqueue(
            Long parentWorkflowId,
            Long parentExecutionId,
            Long childWorkflowId,
            Long userId,
            String idempotencyKey,
            Integer parentVersionNumber,
            long parentCompletedAt,
            int chainDepth,
            WorkflowChainDispatchStatus status,
            int maxAttempts,
            String lastError
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("parentWorkflowId", parentWorkflowId)
                .addValue("parentExecutionId", parentExecutionId)
                .addValue("childWorkflowId", childWorkflowId)
                .addValue("userId", userId)
                .addValue("idempotencyKey", idempotencyKey)
                .addValue("parentVersionNumber", parentVersionNumber)
                .addValue("parentCompletedAt", parentCompletedAt)
                .addValue("chainDepth", chainDepth)
                .addValue("status", status.name())
                .addValue("maxAttempts", maxAttempts)
                .addValue("lastError", truncateError(lastError));
        return jdbcTemplate.update(ENQUEUE_SQL, params);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<WorkflowChainDispatch> claimBatch(String workerId, int batchSize, long leaseSeconds) {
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
    public boolean markDispatched(long id, String workerId, long childExecutionId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("childExecutionId", childExecutionId)
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_DISPATCHED_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRetryWait(long id, String workerId, int attemptCount, Instant nextAttemptAt, String lastError) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .addValue("lastError", truncateError(lastError))
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_RETRY_WAIT_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markFailed(long id, String workerId, int attemptCount, String lastError) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("lastError", truncateError(lastError))
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_FAILED_SQL, params) > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markSkipped(long id, String workerId, String reason) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("workerId", workerId)
                .addValue("lastError", truncateError(reason))
                .addValue("now", Timestamp.from(Instant.now()));
        return jdbcTemplate.update(MARK_SKIPPED_SQL, params) > 0;
    }

    private static WorkflowChainDispatch mapRow(ResultSet rs) throws SQLException {
        Timestamp nextAttemptTs = rs.getTimestamp("next_attempt_at");
        Timestamp lockedUntilTs = rs.getTimestamp("locked_until");
        int parentVerRaw = rs.getInt("parent_version_number");
        Integer parentVer = rs.wasNull() ? null : parentVerRaw;
        long childExecRaw = rs.getLong("child_execution_id");
        Long childExecId = rs.wasNull() ? null : childExecRaw;

        return new WorkflowChainDispatch(
                rs.getLong("id"),
                rs.getLong("parent_workflow_id"),
                rs.getLong("parent_execution_id"),
                rs.getLong("child_workflow_id"),
                rs.getLong("user_id"),
                rs.getString("idempotency_key"),
                parentVer,
                rs.getLong("parent_completed_at"),
                rs.getInt("chain_depth"),
                WorkflowChainDispatchStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                nextAttemptTs != null ? nextAttemptTs.toInstant() : Instant.now(),
                rs.getString("locked_by"),
                lockedUntilTs != null ? lockedUntilTs.toInstant() : null,
                childExecId,
                rs.getString("last_error")
        );
    }

    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        String sanitized = error.replace('\r', ' ').replace('\n', ' ').trim();
        return sanitized.length() > 500 ? sanitized.substring(0, 500) : sanitized;
    }
}
