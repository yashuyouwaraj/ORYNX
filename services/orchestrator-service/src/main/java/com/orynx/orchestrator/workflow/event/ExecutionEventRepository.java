package com.orynx.orchestrator.workflow.event;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ExecutionEventRepository extends JpaRepository<ExecutionEvent, Long> {
    List<ExecutionEvent> findByWorkflowIdOrderByTimestampDesc(Long workflowId);

    Page<ExecutionEvent> findByWorkflowId(Long workflowId, Pageable pageable);

    Optional<ExecutionEvent> findFirstByWorkflowIdAndTaskIdOrderByIdDesc(Long workflowId, Long taskId);

    Optional<ExecutionEvent> findFirstByWorkflowIdAndTaskIdIsNullAndTaskNameOrderByIdDesc(Long workflowId, String taskName);

    Optional<ExecutionEvent> findFirstByWorkflowIdAndTaskNameOrderByIdDesc(Long workflowId, String taskName);

    boolean existsByWorkflowIdAndEventId(Long workflowId, String eventId);

    @Query("SELECT COUNT(e) FROM ExecutionEvent e, Workflow w WHERE e.workflowId = w.id AND w.userId = :userId")
    long countByWorkflowUserId(@Param("userId") Long userId);

    @Query("SELECT COUNT(e) FROM ExecutionEvent e, Workflow w WHERE e.workflowId = w.id AND w.userId = :userId AND e.traceId IS NOT NULL")
    long countTracedByWorkflowUserId(@Param("userId") Long userId);

    @Query("SELECT COUNT(e) FROM ExecutionEvent e, Workflow w WHERE e.workflowId = w.id AND w.userId = :userId AND e.outcome = 'FAILURE'")
    long countFailuresByWorkflowUserId(@Param("userId") Long userId);

    @Query("""
            SELECT e FROM ExecutionEvent e, Workflow w
            WHERE e.workflowId = w.id
              AND w.userId = :userId
              AND e.traceId = :traceId
            ORDER BY e.timestamp ASC, e.id ASC
            """)
    List<ExecutionEvent> findByTraceIdAndUserIdOrderByTimestampAscIdAsc(
            @Param("traceId") String traceId,
            @Param("userId") Long userId,
            Pageable pageable
    );

    @Query("""
            SELECT e FROM ExecutionEvent e
            WHERE e.workflowId = :workflowId
              AND (:taskId IS NULL OR e.taskId = :taskId)
              AND (:executionId IS NULL OR e.executionId = :executionId)
              AND (:eventType IS NULL OR e.eventType = :eventType)
              AND (:eventCategory IS NULL OR e.eventCategory = :eventCategory)
              AND (:outcome IS NULL OR e.outcome = :outcome)
              AND (:fromTs IS NULL OR e.timestamp >= :fromTs)
              AND (:toTs IS NULL OR e.timestamp <= :toTs)
              AND (:cursorTs IS NULL OR e.timestamp < :cursorTs OR (e.timestamp = :cursorTs AND e.id < :cursorId))
            ORDER BY e.timestamp DESC, e.id DESC
            """)
    List<ExecutionEvent> findTimelineEvents(
            @Param("workflowId") Long workflowId,
            @Param("taskId") Long taskId,
            @Param("executionId") Long executionId,
            @Param("eventType") String eventType,
            @Param("eventCategory") String eventCategory,
            @Param("outcome") String outcome,
            @Param("fromTs") Long fromTs,
            @Param("toTs") Long toTs,
            @Param("cursorTs") Long cursorTs,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );
}
