package com.orynx.orchestrator.hitl;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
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

    @Modifying
    @Query(value = """
            INSERT INTO human_waits (
                user_id, workflow_id, execution_id, task_key, wait_type, prompt,
                expected_signal_name, status, expires_at, resume_dispatch_status,
                version, created_at, updated_at
            ) VALUES (
                :userId, :workflowId, :executionId, :taskKey, :waitType, :prompt,
                :expectedSignalName, 'PENDING', :expiresAt, 'NOT_REQUIRED',
                0, :nowMs, :nowMs
            )
            ON CONFLICT (execution_id, COALESCE(task_key, '')) WHERE status = 'PENDING'
            DO NOTHING
            """, nativeQuery = true)
    int insertPendingIfAbsent(
            @Param("userId") Long userId,
            @Param("workflowId") Long workflowId,
            @Param("executionId") Long executionId,
            @Param("taskKey") String taskKey,
            @Param("waitType") String waitType,
            @Param("prompt") String prompt,
            @Param("expectedSignalName") String expectedSignalName,
            @Param("expiresAt") Long expiresAt,
            @Param("nowMs") long nowMs
    );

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

    @Modifying
    @Query(value = """
            UPDATE human_waits
            SET decision_payload_json = :updatedPayloadJson,
                version = version + 1,
                updated_at = :nowMs
            WHERE id = :id
              AND user_id = :userId
              AND status = 'APPROVED'
              AND version = :expectedVersion
              AND (decision_payload_json IS NULL OR decision_payload_json NOT LIKE '%"consumedAt"%')
            """, nativeQuery = true)
    int consumeApprovedWaitAtomically(
            @Param("id") Long id,
            @Param("userId") Long userId,
            @Param("expectedVersion") Long expectedVersion,
            @Param("updatedPayloadJson") String updatedPayloadJson,
            @Param("nowMs") long nowMs
    );
}
