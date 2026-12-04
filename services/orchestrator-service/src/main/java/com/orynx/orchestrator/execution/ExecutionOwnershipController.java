package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.security.UserContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped minimal execution ownership lookup used by downstream services
 * (such as {@code memory-service}) to verify execution ownership and {@code sourceExecutionId}
 * provenance when no {@code workflowId} is provided.
 */
@RestController
@RequestMapping("/api/v1/executions")
public class ExecutionOwnershipController {

    private final WorkflowExecutionRepository workflowExecutionRepository;

    public ExecutionOwnershipController(WorkflowExecutionRepository workflowExecutionRepository) {
        this.workflowExecutionRepository = workflowExecutionRepository;
    }

    public record ExecutionOwnershipResponse(Long executionId, Long workflowId, String status) {
    }

    @GetMapping("/{executionId}")
    public ResponseEntity<ExecutionOwnershipResponse> getExecutionOwnership(@PathVariable Long executionId) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        WorkflowExecution execution = workflowExecutionRepository.findById(executionId)
                .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                .orElseThrow(() -> new WorkflowNotFoundException("Execution not found: " + executionId));

        return ResponseEntity.ok(new ExecutionOwnershipResponse(
                execution.getId(),
                execution.getWorkflow().getId(),
                execution.getStatus() != null ? execution.getStatus().name() : null
        ));
    }
}
