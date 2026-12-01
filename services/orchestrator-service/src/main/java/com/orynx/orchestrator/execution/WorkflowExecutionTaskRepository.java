package com.orynx.orchestrator.execution;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkflowExecutionTaskRepository extends JpaRepository<WorkflowExecutionTask, Long> {

    List<WorkflowExecutionTask> findByExecutionIdOrderByExecutionOrderAscIdAsc(Long executionId);

    Page<WorkflowExecutionTask> findByExecutionId(Long executionId, Pageable pageable);

    Optional<WorkflowExecutionTask> findByExecutionIdAndTaskKey(Long executionId, String taskKey);

    Optional<WorkflowExecutionTask> findByExecutionIdAndExecutionOrder(Long executionId, Integer executionOrder);
}
