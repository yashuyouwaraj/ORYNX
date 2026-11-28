package com.orynx.orchestrator.outbox;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * Step 33A: PostgreSQL-native transactional outbox store using short REQUIRES_NEW
 * transactions for claiming, fenced finalization, fail-fast batch release, and
 * safe PUBLISHED-only retention cleanup.
 */
@Repository
@RequiredArgsConstructor
@Slf4j
public class OrchestratorOutboxStore {

    private static final String CLAIM_SQL = """
            WITH eligible AS (
                SELECT o.id
                FROM orchestrator_outbox_events o
                WHERE (
                    (o.status IN ('PENDING', 'RETRY_WAIT') AND o.next_attempt_at <= :now)
                    OR (o.status = 'CLAIMED' AND o.locked_until <= :now)
                )
                AND NOT EXISTS (
                    SELECT 1
                    FROM orchestrator_outbox_events earlier
                    WHERE earlier.aggregate_id = o.aggregate_id
                      AND earlier.id < o.id
                      AND earlier.status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT')
                )
                ORDER BY o.id ASC
                LIMIT :batchSize
                FOR UPDATE OF o SKIP LOCKED
            )
            UPDATE orchestrator_outbox_events target
            SET status = 'CLAIMED',
                locked_by = :relayId,
                locked_until = :leaseUntil,
                updated_at = :now
            FROM eligible
            WHERE target.id = eligible.id
            RETURNING target.*
            """;

    private static final String MARK_PUBLISHED_FENCED_SQL = """
            UPDATE orchestrator_outbox_events
            SET status = 'PUBLISHED',
                published_at = :now,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :relayId
            """;

    private static final String MARK_RETRY_WAIT_FENCED_SQL = """
            UPDATE orchestrator_outbox_events
            SET status = 'RETRY_WAIT',
                attempt_count = :attemptCount,
                next_attempt_at = :nextAttemptAt,
                last_error = :lastError,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :relayId
            """;

    private static final String MARK_DEAD_LETTERED_FENCED_SQL = """
            UPDATE orchestrator_outbox_events
            SET status = 'DEAD_LETTERED',
                attempt_count = :attemptCount,
                last_error = :lastError,
                updated_at = :now,
                locked_by = NULL,
                locked_until = NULL
            WHERE id = :id
              AND status = 'CLAIMED'
              AND locked_by = :relayId
            """;

    private static final String RELEASE_UNPROCESSED_FENCED_SQL = """
            UPDATE orchestrator_outbox_events
            SET status = CASE WHEN attempt_count > 0 THEN 'RETRY_WAIT' ELSE 'PENDING' END,
                locked_by = NULL,
                locked_until = NULL,
                updated_at = :now
            WHERE id IN (:ids)
              AND status = 'CLAIMED'
              AND locked_by = :relayId
            """;

    private static final String DELETE_PUBLISHED_BEFORE_SQL = """
            DELETE FROM orchestrator_outbox_events
            WHERE id IN (
                SELECT id
                FROM orchestrator_outbox_events
                WHERE status = 'PUBLISHED'
                  AND published_at < :cutoff
                ORDER BY id ASC
                LIMIT :batchSize
            )
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<OrchestratorOutboxEvent> claimNextBatch(
            String relayId,
            int batchSize,
            long leaseDurationSeconds,
            Instant now
    ) {
        Instant effectiveNow = now != null ? now : Instant.now();
        Instant leaseUntil = effectiveNow.plusSeconds(Math.max(10L, leaseDurationSeconds));
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("now", Timestamp.from(effectiveNow))
                .addValue("leaseUntil", Timestamp.from(leaseUntil))
                .addValue("relayId", relayId)
                .addValue("batchSize", Math.max(1, batchSize));

        List<OrchestratorOutboxEvent> claimed = jdbcTemplate.query(CLAIM_SQL, params, ROW_MAPPER);
        claimed.sort((a, b) -> Long.compare(a.getId(), b.getId()));
        return claimed;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markPublishedFenced(long id, String relayId, Instant now) {
        Instant effectiveNow = now != null ? now : Instant.now();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("relayId", relayId)
                .addValue("now", Timestamp.from(effectiveNow));
        return jdbcTemplate.update(MARK_PUBLISHED_FENCED_SQL, params) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRetryWaitFenced(
            long id,
            String relayId,
            int nextAttemptCount,
            Instant nextAttemptAt,
            String sanitizedError,
            Instant now
    ) {
        Instant effectiveNow = now != null ? now : Instant.now();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("relayId", relayId)
                .addValue("attemptCount", Math.max(1, nextAttemptCount))
                .addValue("nextAttemptAt", Timestamp.from(nextAttemptAt))
                .addValue("lastError", sanitizedError)
                .addValue("now", Timestamp.from(effectiveNow));
        return jdbcTemplate.update(MARK_RETRY_WAIT_FENCED_SQL, params) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markDeadLetteredFenced(
            long id,
            String relayId,
            int nextAttemptCount,
            String sanitizedError,
            Instant now
    ) {
        Instant effectiveNow = now != null ? now : Instant.now();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("relayId", relayId)
                .addValue("attemptCount", Math.max(1, nextAttemptCount))
                .addValue("lastError", sanitizedError)
                .addValue("now", Timestamp.from(effectiveNow));
        return jdbcTemplate.update(MARK_DEAD_LETTERED_FENCED_SQL, params) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int releaseUnprocessedFenced(List<Long> ids, String relayId, Instant now) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        Instant effectiveNow = now != null ? now : Instant.now();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("ids", ids)
                .addValue("relayId", relayId)
                .addValue("now", Timestamp.from(effectiveNow));
        return jdbcTemplate.update(RELEASE_UNPROCESSED_FENCED_SQL, params);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int deletePublishedBefore(Instant cutoff, int batchSize) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("cutoff", Timestamp.from(cutoff))
                .addValue("batchSize", Math.max(1, batchSize));
        return jdbcTemplate.update(DELETE_PUBLISHED_BEFORE_SQL, params);
    }

    private static final RowMapper<OrchestratorOutboxEvent> ROW_MAPPER = new RowMapper<>() {
        @Override
        public OrchestratorOutboxEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
            return OrchestratorOutboxEvent.builder()
                    .id(rs.getLong("id"))
                    .eventId(rs.getString("event_id"))
                    .aggregateType(rs.getString("aggregate_type"))
                    .aggregateId(rs.getString("aggregate_id"))
                    .eventType(rs.getString("event_type"))
                    .topic(rs.getString("topic"))
                    .partitionKey(rs.getString("partition_key"))
                    .payloadJson(rs.getString("payload_json"))
                    .headersJson(rs.getString("headers_json"))
                    .status(OutboxEventStatus.valueOf(rs.getString("status")))
                    .attemptCount(rs.getInt("attempt_count"))
                    .maxAttempts(rs.getInt("max_attempts"))
                    .nextAttemptAt(toInstant(rs.getTimestamp("next_attempt_at")))
                    .lockedBy(rs.getString("locked_by"))
                    .lockedUntil(toInstant(rs.getTimestamp("locked_until")))
                    .lastError(rs.getString("last_error"))
                    .replayCount(rs.getInt("replay_count"))
                    .createdAt(toInstant(rs.getTimestamp("created_at")))
                    .updatedAt(toInstant(rs.getTimestamp("updated_at")))
                    .publishedAt(toInstant(rs.getTimestamp("published_at")))
                    .lastReplayedAt(toInstant(rs.getTimestamp("last_replayed_at")))
                    .build();
        }

        private Instant toInstant(Timestamp ts) {
            return ts != null ? ts.toInstant() : null;
        }
    };
}
