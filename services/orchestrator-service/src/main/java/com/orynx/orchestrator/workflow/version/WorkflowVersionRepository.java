package com.orynx.orchestrator.workflow.version;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface WorkflowVersionRepository extends JpaRepository<WorkflowVersion, Long> {

    List<WorkflowVersion> findByWorkflowIdOrderByVersionNumberDesc(Long workflowId);

    Optional<WorkflowVersion> findByWorkflowIdAndVersionNumber(Long workflowId, Integer versionNumber);

    Optional<WorkflowVersion> findFirstByWorkflowIdOrderByVersionNumberDesc(Long workflowId);
}
