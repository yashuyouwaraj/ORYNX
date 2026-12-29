package com.orynx.memory.semantic;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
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

    long countByStatus(String status);
}
