package com.orynx.orchestrator.connector;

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
 * PostgreSQL-native durable store for connector delivery claiming, bounded crash recovery,
 * fenced status transitions, and lease-based polling subscription claiming.
 * Mirrors WebhookDeliveryStore exactly.
 */
@Repository
@RequiredArgsConstructor
public class ConnectorDeliveryStore {

    public record ConnectorDeliveryRecord(
            Long id,
            Long subscriptionId,
            Long userId,
            ConnectorProviderType provider,
            String eventType,
            String externalEventId,
            String normalizedPayloadJson,
            int attemptCount,
            int maxAttempts
    ) {}

    public record DeliveryState(ConnectorDeliveryStatus status, Long executionId, String failureReason) {}

    private static final String EXHAUST_EXPIRED_CLAIMS_SQL = """
            WITH exhausted AS (
                SELECT d.id
                FROM connector_deliveries d
                WHERE d.status = 'CLAIMED'
                  AND d.locked_until <= :now
                  AND d.attempt_count >= d.max_attempts
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE connector_deliveries target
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
                FROM connector_deliveries d
                WHERE (
                    (d.status = 'ACCEPTED' AND d.next_attempt_at <= :now AND d.attempt_count < d.max_attempts)
                    OR (d.status = 'CLAIMED' AND d.locked_until <= :now AND d.attempt_count < d.max_attempts)
                )
                ORDER BY d.id ASC
                LIMIT :batchSize
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE connector_deliveries target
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
                FROM connector_deliveries d
                WHERE d.id = :id
                  AND (
                      (d.status = 'ACCEPTED' AND d.next_attempt_at <= :now AND d.attempt_count < d.max_attempts)
                      OR (d.status = 'CLAIMED' AND d.locked_until <= :now AND d.attempt_count < d.max_attempts)
                  )
                FOR UPDATE OF d SKIP LOCKED
            )
            UPDATE connector_deliveries target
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
            UPDATE connector_deliveries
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
            UPDATE connector_deliveries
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
            UPDATE connector_deliveries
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
            SELECT status, execution_id, failure_reason
            FROM connector_deliveries
            WHERE id = :id
            """;

    private static final String CLAIM_DUE_POLL_SUBSCRIPTIONS_SQL = """
            WITH due AS (
                SELECT s.id
                FROM connector_subscriptions s
                WHERE s.enabled = TRUE
                  AND s.status = 'ACTIVE'
                  AND s.provider IN ('GMAIL', 'GOOGLE_SHEETS', 'GOOGLE_DRIVE')
                  AND (s.next_poll_at IS NULL OR s.next_poll_at <= :now)
                  AND (s.poll_locked_until IS NULL OR s.poll_locked_until <= :now)
                ORDER BY COALESCE(s.next_poll_at, s.created_at) ASC, s.id ASC
                LIMIT :batchSize
                FOR UPDATE OF s SKIP LOCKED
            )
            UPDATE connector_subscriptions target
            SET poll_locked_by = :workerId,
                poll_locked_until = :leaseUntil,
                updated_at = :now
            FROM due
            WHERE target.id = due.id
            RETURNING target.id
            """;

    private static final String RELEASE_POLL_LEASE_SQL = """
            UPDATE connector_subscriptions
            SET poll_locked_by = NULL,
                poll_locked_until = NULL,
                next_poll_at = :nextPollAt,
                poll_cursor_json = :pollCursorJson,
                last_error = :lastError,
                updated_at = :now
            WHERE id = :id
              AND poll_locked_by = :workerId
            """;

    private static final RowMapper<ConnectorDeliveryRecord> RECORD_MAPPER = new RowMapper<>() {
        @Override
        public ConnectorDeliveryRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new ConnectorDeliveryRecord(
                    rs.getLong("id"),
                    rs.getLong("subscription_id"),
                    rs.getLong("user_id"),
                    ConnectorProviderType.valueOf(rs.getString("provider")),
                    rs.getString("event_type"),
                    rs.getString("external_event_id"),
                    rs.getString("normalized_payload_json"),
                    rs.getInt("attempt_count"),
                    rs.getInt("max_attempts")
            );
        }
    };

    private final NamedParameterJdbcTemplate jdbc;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<ConnectorDeliveryRecord> claimBatch(String workerId, int batchSize, long leaseSeconds) {
        Instant now = Instant.now();
        Instant leaseUntil = now.plusSeconds(leaseSeconds);
        Timestamp nowTs = Timestamp.from(now);
        jdbc.update(EXHAUST_EXPIRED_CLAIMS_SQL, new MapSqlParameterSource()
                .addValue("now", nowTs)
                .addValue("batchSize", batchSize));
        return jdbc.query(CLAIM_SQL, new MapSqlParameterSource()
                .addValue("now", nowTs)
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("workerId", workerId)
                .addValue("batchSize", batchSize), RECORD_MAPPER);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ConnectorDeliveryRecord> claimById(long deliveryId, String workerId, long leaseSeconds) {
        Instant now = Instant.now();
        Instant leaseUntil = now.plusSeconds(leaseSeconds);
        List<ConnectorDeliveryRecord> rows = jdbc.query(CLAIM_BY_ID_SQL, new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("now", Timestamp.from(now))
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("workerId", workerId), RECORD_MAPPER);
        return rows.stream().findFirst();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markDispatched(long deliveryId, String workerId, Long executionId) {
        int updated = jdbc.update(MARK_DISPATCHED_SQL, new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("workerId", workerId)
                .addValue("executionId", executionId)
                .addValue("now", Timestamp.from(Instant.now())));
        return updated > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean scheduleRetry(long deliveryId, String workerId, int attemptCount, Instant nextAttemptAt, String reason) {
        int updated = jdbc.update(MARK_RETRY_WAIT_SQL, new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .addValue("failureReason", sanitizeReason(reason))
                .addValue("now", Timestamp.from(Instant.now())));
        return updated > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markFailed(long deliveryId, String workerId, int attemptCount, String reason) {
        int updated = jdbc.update(MARK_FAILED_SQL, new MapSqlParameterSource()
                .addValue("id", deliveryId)
                .addValue("workerId", workerId)
                .addValue("attemptCount", attemptCount)
                .addValue("failureReason", sanitizeReason(reason))
                .addValue("now", Timestamp.from(Instant.now())));
        return updated > 0;
    }

    public Optional<DeliveryState> findState(long deliveryId) {
        List<DeliveryState> rows = jdbc.query(FIND_STATE_SQL, new MapSqlParameterSource("id", deliveryId), (rs, rowNum) -> {
            long execId = rs.getLong("execution_id");
            return new DeliveryState(
                    ConnectorDeliveryStatus.valueOf(rs.getString("status")),
                    rs.wasNull() ? null : execId,
                    rs.getString("failure_reason")
            );
        });
        return rows.stream().findFirst();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<Long> claimDuePollingSubscriptions(String workerId, int batchSize, long leaseSeconds) {
        Instant now = Instant.now();
        Instant leaseUntil = now.plusSeconds(leaseSeconds);
        return jdbc.queryForList(CLAIM_DUE_POLL_SUBSCRIPTIONS_SQL, new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("workerId", workerId)
                .addValue("batchSize", batchSize), Long.class);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean releasePollLease(long subscriptionId, String workerId, Instant nextPollAt, String pollCursorJson, String lastError) {
        int updated = jdbc.update(RELEASE_POLL_LEASE_SQL, new MapSqlParameterSource()
                .addValue("id", subscriptionId)
                .addValue("workerId", workerId)
                .addValue("nextPollAt", Timestamp.from(nextPollAt))
                .addValue("pollCursorJson", pollCursorJson != null ? pollCursorJson : "{}")
                .addValue("lastError", sanitizeReason(lastError))
                .addValue("now", Timestamp.from(Instant.now())));
        return updated > 0;
    }

    static String sanitizeReason(String reason) {
        if (reason == null) return null;
        String cleaned = reason.replaceAll("[\\r\\n]+", " ").trim();
        return cleaned.length() > 500 ? cleaned.substring(0, 500) : cleaned;
    }
}
