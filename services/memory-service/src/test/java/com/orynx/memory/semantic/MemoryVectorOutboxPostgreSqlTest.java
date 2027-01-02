package com.orynx.memory.semantic;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Real PostgreSQL 17 integration test for memory_vector_outbox V3 leases,
 * FOR UPDATE SKIP LOCKED concurrent claiming, claim_generation fencing,
 * retry backoff scheduling, max-attempt bounds, and rollback safety.
 *
 * Automatically skipped when Docker Engine is unavailable (disabledWithoutDocker = true).
 */
@Testcontainers(disabledWithoutDocker = true)
class MemoryVectorOutboxPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_mem_outbox_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    private static final String CLAIM_SQL = """
            WITH claimed AS (
                SELECT id FROM memory_vector_outbox
                WHERE status IN ('PENDING', 'FAILED')
                  AND attempts < ?
                  AND next_attempt_at <= ?
                ORDER BY next_attempt_at ASC, id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE memory_vector_outbox o
            SET status = 'PROCESSING',
                claimed_by = ?,
                claimed_at = ?,
                lease_expires_at = ?,
                claim_generation = o.claim_generation + 1,
                updated_at = ?
            FROM claimed c
            WHERE o.id = c.id
            RETURNING o.id, o.claim_generation
            """;

    private static final String RECOVER_SQL = """
            UPDATE memory_vector_outbox
            SET status = 'FAILED',
                attempts = attempts + 1,
                next_attempt_at = ?,
                last_error = 'Processing lease expired; recovered for retry',
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = ?
            WHERE status = 'PROCESSING'
              AND lease_expires_at IS NOT NULL
              AND lease_expires_at <= ?
            """;

    private static final String FINALIZE_COMPLETED_SQL = """
            UPDATE memory_vector_outbox
            SET status = 'COMPLETED',
                last_error = NULL,
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = ?
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_generation = ?
              AND (lease_expires_at IS NULL OR lease_expires_at > ?)
            """;

    private static final String FINALIZE_FAILED_SQL = """
            UPDATE memory_vector_outbox
            SET status = 'FAILED',
                attempts = attempts + 1,
                next_attempt_at = ?,
                last_error = ?,
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = ?
            WHERE id = ?
              AND status = 'PROCESSING'
              AND claim_generation = ?
              AND (lease_expires_at IS NULL OR lease_expires_at > ?)
            """;

    @Test
    void v3ConcurrentSkipLockedLeasesFencingRollbackAndMaxAttempts() throws Exception {
        var mig = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .table("flyway_schema_history_memory")
                .load()
                .migrate();
        assertThat(mig.targetSchemaVersion).isEqualTo("3");

        long now = 1_700_000_000_000L;
        try (Connection c = openConn()) {
            insertOutbox(c, "ev-1", 101L, "PENDING", 0, now - 10);
            insertOutbox(c, "ev-2", 102L, "PENDING", 0, now - 9);
            insertOutbox(c, "ev-future", 103L, "FAILED", 1, now + 60_000L);
            insertOutbox(c, "ev-exhausted", 104L, "FAILED", 5, now - 20);
        }

        // 1-3: Two concurrent workers claim disjoint rows; future and max-attempt rows are skipped
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Callable<List<long[]>> w1 = () -> {
                go.await();
                try (Connection c = openConn()) {
                    return claim(c, 5, now, 1, "worker-1", now + 30_000L);
                }
            };
            Callable<List<long[]>> w2 = () -> {
                go.await();
                try (Connection c = openConn()) {
                    return claim(c, 5, now, 1, "worker-2", now + 30_000L);
                }
            };
            Future<List<long[]>> f1 = pool.submit(w1);
            Future<List<long[]>> f2 = pool.submit(w2);
            go.countDown();
            List<long[]> c1 = f1.get(5, TimeUnit.SECONDS);
            List<long[]> c2 = f2.get(5, TimeUnit.SECONDS);
            assertThat(c1).hasSize(1);
            assertThat(c2).hasSize(1);
            assertThat(c1.get(0)[0]).isNotEqualTo(c2.get(0)[0]);

            long row1Id = c1.get(0)[0];
            long row1Gen = c1.get(0)[1];
            long row2Id = c2.get(0)[0];
            long row2Gen = c2.get(0)[1];

            // 4-5: Before lease expiry, recoverExpiredLeases recovers 0; after expiry, recovers both
            try (Connection c = openConn()) {
                assertThat(recover(c, now + 10_000L)).isZero();
                assertThat(recover(c, now + 31_000L)).isEqualTo(2);
            }

            // 6: Reclaim row1 -> generation increments; stale worker finalize is rejected (0 rows)
            try (Connection c = openConn()) {
                List<long[]> reclaimed = claim(c, 5, now + 31_000L, 1, "worker-3", now + 90_000L);
                assertThat(reclaimed).hasSize(1);
                long reclaimedId = reclaimed.get(0)[0];
                long reclaimedGen = reclaimed.get(0)[1];
                assertThat(reclaimedGen).isEqualTo(2L);

                long staleGen = reclaimedId == row1Id ? row1Gen : row2Gen;
                try (PreparedStatement ps = c.prepareStatement(FINALIZE_COMPLETED_SQL)) {
                    ps.setLong(1, now + 32_000L);
                    ps.setLong(2, reclaimedId);
                    ps.setLong(3, staleGen);
                    ps.setLong(4, now + 32_000L);
                    assertThat(ps.executeUpdate()).isZero();
                }

                // Active claim generation succeeds
                try (PreparedStatement ps = c.prepareStatement(FINALIZE_COMPLETED_SQL)) {
                    ps.setLong(1, now + 32_000L);
                    ps.setLong(2, reclaimedId);
                    ps.setLong(3, reclaimedGen);
                    ps.setLong(4, now + 32_000L);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // 7-9: Second recovered row fails -> preserves attempts & respects next_attempt_at
                long otherId = reclaimedId == row1Id ? row2Id : row1Id;
                List<long[]> reclaimed2 = claim(c, 5, now + 32_000L, 1, "worker-4", now + 90_000L);
                assertThat(reclaimed2).hasSize(1);
                assertThat(reclaimed2.get(0)[0]).isEqualTo(otherId);
                try (PreparedStatement ps = c.prepareStatement(FINALIZE_FAILED_SQL)) {
                    ps.setLong(1, now + 100_000L);
                    ps.setString(2, "transient error");
                    ps.setLong(3, now + 33_000L);
                    ps.setLong(4, otherId);
                    ps.setLong(5, reclaimed2.get(0)[1]);
                    ps.setLong(6, now + 33_000L);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                assertThat(claim(c, 5, now + 34_000L, 5, "worker-5", now + 90_000L)).isEmpty();
            }

            // 10: Rollback releases uncommitted claim
            try (Connection c = openConn()) {
                insertOutbox(c, "ev-rollback", 105L, "PENDING", 0, now - 5);
                c.setAutoCommit(false);
                assertThat(claim(c, 5, now, 1, "worker-rb", now + 30_000L)).hasSize(1);
                c.rollback();
                c.setAutoCommit(true);
                assertThat(claim(c, 5, now, 1, "worker-after-rb", now + 30_000L)).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private Connection openConn() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private void insertOutbox(Connection c, String eventId, long memId, String status, int attempts, long nextAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO memory_vector_outbox
                (event_id, memory_id, user_id, operation, status, attempts, next_attempt_at, claim_generation, created_at, updated_at)
                VALUES (?, ?, 1, 'UPSERT', ?, ?, ?, 0, ?, ?)
                """)) {
            ps.setString(1, eventId);
            ps.setLong(2, memId);
            ps.setString(3, status);
            ps.setInt(4, attempts);
            ps.setLong(5, nextAt);
            ps.setLong(6, nextAt);
            ps.setLong(7, nextAt);
            ps.executeUpdate();
        }
    }

    private List<long[]> claim(Connection c, int maxAttempts, long now, int batchSize, String workerId, long leaseExp) throws SQLException {
        List<long[]> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(CLAIM_SQL)) {
            ps.setInt(1, maxAttempts);
            ps.setLong(2, now);
            ps.setInt(3, batchSize);
            ps.setString(4, workerId);
            ps.setLong(5, now);
            ps.setLong(6, leaseExp);
            ps.setLong(7, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new long[]{rs.getLong(1), rs.getLong(2)});
                }
            }
        }
        return out;
    }

    private int recover(Connection c, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(RECOVER_SQL)) {
            ps.setLong(1, now);
            ps.setLong(2, now);
            ps.setLong(3, now);
            return ps.executeUpdate();
        }
    }
}
