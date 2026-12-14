package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.workflow.WorkflowStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WorkflowExecutionRepository extends JpaRepository<WorkflowExecution, Long> {
    List<WorkflowExecution> findByWorkflowIdOrderByStartedAtDesc(Long workflowId);

    Page<WorkflowExecution> findByWorkflowId(Long workflowId, Pageable pageable);

    Optional<WorkflowExecution> findFirstByWorkflowIdOrderByStartedAtDesc(Long workflowId);

    Optional<WorkflowExecution> findFirstByWorkflowIdOrderByStartedAtDescIdDesc(Long workflowId);

    Optional<WorkflowExecution> findFirstByWorkflowIdAndStatusInOrderByStartedAtDescIdDesc(
            Long workflowId, Collection<WorkflowStatus> statuses
    );

    Optional<WorkflowExecution> findByIdAndWorkflowId(Long id, Long workflowId);

    Optional<WorkflowExecution> findByWorkflowIdAndUserIdAndIdempotencyKey(
            Long workflowId,
            Long userId,
            String idempotencyKey
    );

    Optional<WorkflowExecution> findByWorkflowIdAndIdempotencyKey(
            Long workflowId,
            String idempotencyKey
    );

    @Query("""
            select e from WorkflowExecution e
            join fetch e.workflow w
            where e.parentExecutionId = :parentExecutionId
              and w.userId = :userId
            order by e.startedAt desc, e.id desc
            """)
    List<WorkflowExecution> findByParentExecutionIdAndWorkflow_UserIdOrderByStartedAtDescIdDesc(
            @Param("parentExecutionId") Long parentExecutionId,
            @Param("userId") Long userId);

    @Query("select e from WorkflowExecution e join fetch e.workflow w where e.id in :ids")
    List<WorkflowExecution> findAllByIdWithWorkflow(@Param("ids") Collection<Long> ids);

    long countByWorkflowIdAndStatusIn(Long workflowId, Collection<WorkflowStatus> statuses);

    /**
     * Atomically advances {@code last_completed_execution_order} without touching {@code status}
     * or terminal timestamps, preventing concurrent {@code task-completed} consumers from
     * overwriting a newer {@code PAUSED} or {@code COMPLETED} execution state with a stale entity.
     */
    @Modifying
    @Query(value = """
            UPDATE workflow_executions
            SET last_completed_execution_order = :watermark
            WHERE id = :executionId
              AND status <> 'CANCELLED'
              AND (last_completed_execution_order IS NULL OR last_completed_execution_order < :watermark)
            """, nativeQuery = true)
    int advanceLastCompletedExecutionOrder(
            @Param("executionId") Long executionId,
            @Param("watermark") Integer watermark
    );

    /**
     * Atomically advances {@code execution_generation} without overwriting {@code status}
     * or other lifecycle columns on concurrent task-event processing.
     */
    @Modifying
    @Query(value = """
            UPDATE workflow_executions
            SET execution_generation = :generation
            WHERE id = :executionId
              AND status <> 'CANCELLED'
              AND (execution_generation IS NULL OR execution_generation < :generation)
            """, nativeQuery = true)
    int advanceExecutionGenerationIfHigher(
            @Param("executionId") Long executionId,
            @Param("generation") Long generation
    );

    /**
     * Atomically transitions a running execution to a terminal completion state ({@code COMPLETED}
     * or {@code FAILED}) with its terminal timestamps without touching {@code last_completed_execution_order},
     * preventing a concurrent {@code workflow-completed} consumer from regressing a watermark just
     * advanced by {@code task-completed}.
     */
    @Modifying
    @Query(value = """
            UPDATE workflow_executions
            SET status = :status,
                completed_at = :completedAt,
                duration_ms = :durationMs
            WHERE id = :executionId
              AND status NOT IN ('CANCELLED', 'COMPLETED', 'FAILED', 'PAUSED')
            """, nativeQuery = true)
    int completeExecution(
            @Param("executionId") Long executionId,
            @Param("status") String status,
            @Param("completedAt") long completedAt,
            @Param("durationMs") Long durationMs
    );
}
