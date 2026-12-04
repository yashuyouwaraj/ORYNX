package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentNotFoundException;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Internal service-to-service ownership verification endpoints protected by
 * {@code X-Service-Auth} + {@code X-User-Id} in {@link UserContextFilter}.
 * Enables background callers (e.g., {@code memory-service} snapshot resolution for
 * scheduled, webhook, or resumed executions) to verify workflow, execution, and agent
 * ownership without a user Bearer JWT while preserving strict tenant isolation.
 */
@RestController
@RequestMapping("/api/v1/internal/ownership")
public class InternalOwnershipController {

    private final WorkflowRepository workflowRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final AgentRepository agentRepository;

    public InternalOwnershipController(
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            AgentRepository agentRepository
    ) {
        this.workflowRepository = workflowRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.agentRepository = agentRepository;
    }

    @GetMapping("/workflows/{workflowId}")
    public ResponseEntity<Map<String, Object>> verifyWorkflowOwnership(@PathVariable Long workflowId) {
        Long userId = requireTenantUserId();
        if (workflowRepository.findByIdAndUserId(workflowId, userId).isEmpty()) {
            throw new WorkflowNotFoundException("Workflow not found: " + workflowId);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owned", true);
        body.put("workflowId", workflowId);
        return ResponseEntity.ok(body);
    }

    @GetMapping("/executions/{executionId}")
    public ResponseEntity<Map<String, Object>> verifyExecutionOwnership(
            @PathVariable Long executionId,
            @RequestParam(required = false) Long workflowId
    ) {
        Long userId = requireTenantUserId();
        WorkflowExecution execution = workflowExecutionRepository.findById(executionId)
                .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                .filter(e -> workflowId == null || workflowId.equals(e.getWorkflow().getId()))
                .orElseThrow(() -> new WorkflowNotFoundException("Execution not found: " + executionId));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owned", true);
        body.put("executionId", execution.getId());
        body.put("workflowId", execution.getWorkflow().getId());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/agents/{agentKey}")
    public ResponseEntity<Map<String, Object>> verifyAgentOwnership(
            @PathVariable String agentKey,
            @RequestParam(defaultValue = "false") boolean requireActive
    ) {
        Long userId = requireTenantUserId();
        String trimmed = agentKey != null ? agentKey.trim() : "";
        if (trimmed.isEmpty() || !AgentService.AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new AgentValidationException("agentKey must match ^[A-Za-z0-9._-]{2,64}$");
        }
        Agent agent = agentRepository.findByUserIdAndAgentKey(userId, trimmed)
                .filter(a -> !requireActive || a.getStatus() == AgentStatus.ACTIVE)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found: " + trimmed));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owned", true);
        body.put("agentKey", agent.getAgentKey());
        body.put("status", agent.getStatus() != null ? agent.getStatus().name() : null);
        return ResponseEntity.ok(body);
    }

    private Long requireTenantUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }
}
