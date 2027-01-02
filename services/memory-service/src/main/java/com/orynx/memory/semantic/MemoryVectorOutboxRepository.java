package com.orynx.memory.semantic;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface MemoryVectorOutboxRepository extends JpaRepository<MemoryVectorOutboxEntry, Long> {

    @Query("""
            SELECT o FROM MemoryVectorOutboxEntry o
            WHERE o.status IN ('PENDING', 'FAILED')
              AND o.attempts < :maxAttempts
              AND o.nextAttemptAt <= :now
            ORDER BY o.nextAttemptAt ASC, o.id ASC
            """)
    List<MemoryVectorOutboxEntry> findDueBatch(
            @Param("maxAttempts") int maxAttempts,
            @Param("now") long now,
            Pageable pageable
    );

    /**
     * Concurrency-safe PostgreSQL claim using FOR UPDATE SKIP LOCKED with processing lease
     * and monotonically incremented claim_generation fencing token.
     */
    @Query(value = """
            WITH claimed AS (
                SELECT id FROM memory_vector_outbox
                WHERE status IN ('PENDING', 'FAILED')
                  AND attempts < :maxAttempts
                  AND next_attempt_at <= :now
                ORDER BY next_attempt_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
            )
            UPDATE memory_vector_outbox o
            SET status = 'PROCESSING',
                claimed_by = :workerId,
                claimed_at = :now,
                lease_expires_at = :leaseExpiresAt,
                claim_generation = o.claim_generation + 1,
                updated_at = :now
            FROM claimed c
            WHERE o.id = c.id
            RETURNING o.*
            """, nativeQuery = true)
    List<MemoryVectorOutboxEntry> claimDueBatch(
            @Param("maxAttempts") int maxAttempts,
            @Param("now") long now,
            @Param("batchSize") int batchSize,
            @Param("workerId") String workerId,
            @Param("leaseExpiresAt") long leaseExpiresAt
    );

    /**
     * Recovers abandoned PROCESSING rows whose lease has expired so they become eligible
     * for retry on the next claim pass without losing attempt counts.
     */
    @Modifying
    @Query(value = """
            UPDATE memory_vector_outbox
            SET status = 'FAILED',
                attempts = attempts + 1,
                next_attempt_at = :now,
                last_error = 'Processing lease expired; recovered for retry',
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = :now
            WHERE status = 'PROCESSING'
              AND lease_expires_at IS NOT NULL
              AND lease_expires_at <= :now
            """, nativeQuery = true)
    int recoverExpiredLeases(@Param("now") long now);

    /**
     * Fenced completion update: succeeds only if the caller still holds the active PROCESSING
     * claim matching expectedGeneration and an unexpired lease.
     */
    @Modifying
    @Query(value = """
            UPDATE memory_vector_outbox
            SET status = 'COMPLETED',
                last_error = NULL,
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = :now
            WHERE id = :id
              AND status = 'PROCESSING'
              AND claim_generation = :expectedGeneration
              AND (lease_expires_at IS NULL OR lease_expires_at > :now)
            """, nativeQuery = true)
    int finalizeCompleted(
            @Param("id") long id,
            @Param("expectedGeneration") long expectedGeneration,
            @Param("now") long now
    );

    /**
     * Fenced failure update: succeeds only if the caller still holds the active PROCESSING
     * claim matching expectedGeneration and an unexpired lease.
     */
    @Modifying
    @Query(value = """
            UPDATE memory_vector_outbox
            SET status = 'FAILED',
                attempts = attempts + 1,
                next_attempt_at = :nextAttemptAt,
                last_error = :lastError,
                failure_classification = 'RETRYABLE',
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = :now
            WHERE id = :id
              AND status = 'PROCESSING'
              AND claim_generation = :expectedGeneration
              AND (lease_expires_at IS NULL OR lease_expires_at > :now)
            """, nativeQuery = true)
    int finalizeFailed(
            @Param("id") long id,
            @Param("expectedGeneration") long expectedGeneration,
            @Param("nextAttemptAt") long nextAttemptAt,
            @Param("lastError") String lastError,
            @Param("now") long now
    );

    /**
     * Fenced terminal transition: moves a PROCESSING row directly to DEAD_LETTER so normal
     * workers can never reclaim it. Succeeds only for matching claim_generation and unexpired lease.
     */
    @Modifying
    @Query(value = """
            UPDATE memory_vector_outbox
            SET status = 'DEAD_LETTER',
                attempts = attempts + 1,
                failure_classification = :failureClassification,
                dead_lettered_at = :now,
                last_error = :lastError,
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                updated_at = :now
            WHERE id = :id
              AND status = 'PROCESSING'
              AND claim_generation = :expectedGeneration
              AND (lease_expires_at IS NULL OR lease_expires_at > :now)
            """, nativeQuery = true)
    int finalizeDeadLetter(
            @Param("id") long id,
            @Param("expectedGeneration") long expectedGeneration,
            @Param("failureClassification") String failureClassification,
            @Param("lastError") String lastError,
            @Param("now") long now
    );

    /**
     * Authorized replay of a DEAD_LETTER entry scoped strictly to tenant userId and orgRefId.
     * Increments claim_generation to fence any prior stale workers.
     */
    @Modifying
    @Query(value = """
            UPDATE memory_vector_outbox
            SET status = 'PENDING',
                attempts = 0,
                next_attempt_at = :now,
                failure_classification = NULL,
                dead_lettered_at = NULL,
                replayed_at = :now,
                last_error = NULL,
                claimed_by = NULL,
                claimed_at = NULL,
                lease_expires_at = NULL,
                claim_generation = claim_generation + 1,
                updated_at = :now
            WHERE id = :id
              AND user_id = :userId
              AND org_ref_id = :orgRefId
              AND status = 'DEAD_LETTER'
            """, nativeQuery = true)
    int replayDeadLetter(
            @Param("id") long id,
            @Param("userId") long userId,
            @Param("orgRefId") long orgRefId,
            @Param("now") long now
    );

    long countByStatus(String status);

    long countByUserIdAndOrgRefIdAndStatus(Long userId, Long orgRefId, String status);

    @Query("SELECT MIN(o.createdAt) FROM MemoryVectorOutboxEntry o WHERE o.status = 'PENDING'")
    Long findOldestPendingCreatedAt();
}
