package com.orynx.orchestrator.schedule;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowScheduleRepository extends JpaRepository<WorkflowSchedule, Long> {

    @EntityGraph(attributePaths = "workflow")
    Page<WorkflowSchedule> findByUserIdOrderByIdDesc(Long userId, Pageable pageable);

    @EntityGraph(attributePaths = "workflow")
    Page<WorkflowSchedule> findByWorkflowIdAndUserId(Long workflowId, Long userId, Pageable pageable);

    @EntityGraph(attributePaths = "workflow")
    Page<WorkflowSchedule> findAllByOrderByIdDesc(Pageable pageable);

    @EntityGraph(attributePaths = "workflow")
    Optional<WorkflowSchedule> findByIdAndUserId(Long id, Long userId);

    @EntityGraph(attributePaths = "workflow")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WorkflowSchedule s WHERE s.id = :id AND s.userId = :userId")
    Optional<WorkflowSchedule> findByIdAndUserIdForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WorkflowSchedule s WHERE s.id = :id")
    Optional<WorkflowSchedule> findByIdForUpdate(@Param("id") Long id);

    /**
     * Claims due schedules or schedules with expired claims using PostgreSQL FOR UPDATE SKIP LOCKED
     * so concurrent orchestrator instances never block each other or claim the same row simultaneously.
     */
    @Query(value = """
            SELECT * FROM workflow_schedules
            WHERE enabled = TRUE
              AND paused = FALSE
              AND next_fire_at IS NOT NULL
              AND next_fire_at <= :nowMs
              AND (claim_expires_at IS NULL OR claim_expires_at <= :nowMs)
            ORDER BY next_fire_at ASC, id ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<WorkflowSchedule> findDueAndClaimableForUpdateSkipLocked(
            @Param("nowMs") long nowMs,
            @Param("limit") int limit
    );
}
