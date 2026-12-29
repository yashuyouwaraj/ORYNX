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
     * Concurrency-safe PostgreSQL claim using FOR UPDATE SKIP LOCKED so multiple
     * memory-service replicas never double-process the same outbox item.
     */
    @Modifying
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
            SET status = 'PROCESSING', updated_at = :now
            FROM claimed c
            WHERE o.id = c.id
            RETURNING o.*
            """, nativeQuery = true)
    List<MemoryVectorOutboxEntry> claimDueBatch(
            @Param("maxAttempts") int maxAttempts,
            @Param("now") long now,
            @Param("batchSize") int batchSize
    );

    long countByStatus(String status);
}
