package com.orynx.orchestrator.hitl;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface HumanWaitRepository extends JpaRepository<HumanWait, Long>, JpaSpecificationExecutor<HumanWait> {

    Optional<HumanWait> findByIdAndUserId(Long id, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM HumanWait w WHERE w.id = :id AND w.userId = :userId")
    Optional<HumanWait> findByIdAndUserIdForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    boolean existsByExecutionIdAndStatus(Long executionId, HumanWaitStatus status);

    List<HumanWait> findByExecutionIdAndStatus(Long executionId, HumanWaitStatus status);

    Optional<HumanWait> findByExecutionIdAndTaskKeyAndStatus(Long executionId, String taskKey, HumanWaitStatus status);

    @Query(value = """
            SELECT * FROM human_waits
            WHERE status = 'PENDING'
              AND expires_at IS NOT NULL
              AND expires_at <= :nowMs
            ORDER BY expires_at ASC, id ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<HumanWait> findExpiredPendingForUpdateSkipLocked(
            @Param("nowMs") long nowMs,
            @Param("limit") int limit
    );
}
