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
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.connector.ConnectorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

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
    private final ConnectorService connectorService;

    @Autowired(required = false)
    private WorkflowService workflowService;

    @Autowired(required = false)
    private com.orynx.orchestrator.enterprise.EnterpriseService enterpriseService;

    public InternalOwnershipController(
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            AgentRepository agentRepository
    ) {
        this(workflowRepository, workflowExecutionRepository, agentRepository, null);
    }

    @Autowired
    public InternalOwnershipController(
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            AgentRepository agentRepository,
            ConnectorService connectorService
    ) {
        this.workflowRepository = workflowRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.agentRepository = agentRepository;
        this.connectorService = connectorService;
    }

    @GetMapping("/workflows/{workflowId}")
    public ResponseEntity<Map<String, Object>> verifyWorkflowOwnership(@PathVariable Long workflowId) {
        Long userId = requireTenantUserId();
        var wf = workflowRepository.findByIdAndUserId(workflowId, userId)
                .orElseThrow(() -> new WorkflowNotFoundException("Workflow not found: " + workflowId));
        if (enterpriseService != null && wf.getOrgRefId() != null) {
            enterpriseService.verifyOrgAccess(userId, wf.getOrgRefId(), false);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owned", true);
        body.put("workflowId", workflowId);
        if (wf.getOrgRefId() != null) {
            body.put("orgRefId", wf.getOrgRefId());
        }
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
        Long orgRefId = execution.getWorkflow().getOrgRefId();
        if (enterpriseService != null && orgRefId != null) {
            enterpriseService.verifyOrgAccess(userId, orgRefId, false);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("owned", true);
        body.put("executionId", execution.getId());
        body.put("workflowId", execution.getWorkflow().getId());
        if (orgRefId != null) {
            body.put("orgRefId", orgRefId);
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/orgs/resolve")
    public ResponseEntity<Map<String, Object>> resolveAuthorizedOrganization(
            @RequestParam(required = false) String orgKey,
            @RequestParam(required = false) Long orgRefId
    ) {
        Long userId = requireTenantUserId();
        if (enterpriseService == null) {
            throw new IllegalStateException("EnterpriseService unavailable");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        boolean hasOrgKey = orgKey != null && !orgKey.isBlank();
        if (orgRefId != null) {
            if (hasOrgKey) {
                Long resolvedByKey = enterpriseService.resolveOrgForCreate(userId, orgKey);
                if (!java.util.Objects.equals(orgRefId, resolvedByKey)) {
                    throw new UnauthorizedException("Conflicting orgKey and orgRefId");
                }
            }
            enterpriseService.verifyOrgAccess(userId, orgRefId, true);
            body.put("authorized", true);
            body.put("orgRefId", orgRefId);
            return ResponseEntity.ok(body);
        }
        Long resolved = enterpriseService.resolveOrgForCreate(userId, orgKey);
        body.put("authorized", true);
        if (resolved != null) {
            body.put("orgRefId", resolved);
        }
        return ResponseEntity.ok(body);
    }

    public record BatchOrgAuthorizeRequest(java.util.List<Long> orgRefIds) {}

    @PostMapping("/orgs/authorize-batch")
    public ResponseEntity<Map<String, Object>> authorizeOrganizationsBatch(
            @RequestBody(required = false) BatchOrgAuthorizeRequest request
    ) {
        Long userId = requireTenantUserId();
        if (enterpriseService == null) {
            throw new IllegalStateException("EnterpriseService unavailable");
        }
        java.util.List<Long> raw = request != null && request.orgRefIds() != null
                ? request.orgRefIds() : java.util.List.of();
        java.util.List<Long> authorized = new java.util.ArrayList<>();
        java.util.Set<Long> seen = new java.util.LinkedHashSet<>();
        for (Long orgRefId : raw) {
            if (seen.size() >= 200) {
                break;
            }
            if (orgRefId == null || orgRefId <= 0 || !seen.add(orgRefId)) {
                continue;
            }
            try {
                enterpriseService.verifyOrgAccess(userId, orgRefId, true);
                authorized.add(orgRefId);
            } catch (UnauthorizedException ignored) {
                // Omit unauthorized, suspended, or revoked organizations (fail closed).
            }
        }
        return ResponseEntity.ok(Map.of("authorizedOrgRefIds", authorized));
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

    @PostMapping("/connectors/connections/{connectionId}/execute")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> executeGoogleConnector(
            @PathVariable Long connectionId,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        if (connectorService == null) {
            throw new IllegalStateException("ConnectorService unavailable");
        }
        Long userId = requireTenantUserId();
        Map<String, Object> req = payload != null ? payload : Map.of();
        String operation = req.get("operation") != null ? String.valueOf(req.get("operation")) : "";
        Map<String, Object> parameters = req.get("parameters") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : Map.of();
        Long executionId = req.get("executionId") instanceof Number n ? n.longValue() : null;
        return ResponseEntity.ok(connectorService.executeGoogleOperation(
                userId, connectionId, operation, parameters, executionId));
    }

    @PostMapping("/workflows/{targetWorkflowId}/call-workflow")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> callChildWorkflow(
            @PathVariable Long targetWorkflowId,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Long userId = requireTenantUserId();
        if (workflowService == null) {
            throw new IllegalStateException("WorkflowService unavailable");
        }
        Map<String, Object> req = payload != null ? payload : Map.of();
        Long parentExecutionId = req.get("parentExecutionId") instanceof Number n ? n.longValue() : null;
        Integer versionNumber = req.get("versionNumber") instanceof Number n ? n.intValue() : null;
        String idempotencyKey = req.get("idempotencyKey") != null ? String.valueOf(req.get("idempotencyKey")) : null;
        Map<String, Object> input = req.get("input") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : Map.of();

        int nextDepth = 0;
        if (parentExecutionId != null) {
            WorkflowExecution parent = workflowExecutionRepository.findById(parentExecutionId)
                    .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                    .orElseThrow(() -> new WorkflowNotFoundException("Parent execution not found: " + parentExecutionId));
            if (parent.getWorkflow().getId().equals(targetWorkflowId)) {
                throw new IllegalArgumentException("CALL_WORKFLOW cannot invoke its own workflow (cycle protection)");
            }
            if (parent.getChainDepth() >= 5) {
                throw new IllegalStateException("CALL_WORKFLOW exceeds maximum chain depth of 5");
            }
            // Indirect cycle protection: walk ancestor chain up to 6 hops
            Set<Long> visitedExecIds = new HashSet<>();
            WorkflowExecution cursor = parent;
            for (int hop = 0; hop < 6 && cursor != null && cursor.getParentExecutionId() != null; hop++) {
                if (!visitedExecIds.add(cursor.getId())) {
                    break;
                }
                Long ancestorExecId = cursor.getParentExecutionId();
                WorkflowExecution ancestor = workflowExecutionRepository.findById(ancestorExecId).orElse(null);
                if (ancestor == null) {
                    break;
                }
                if (ancestor.getWorkflow() != null && targetWorkflowId.equals(ancestor.getWorkflow().getId())) {
                    throw new IllegalArgumentException("CALL_WORKFLOW cycle detected for workflow " + targetWorkflowId);
                }
                cursor = ancestor;
            }
            nextDepth = parent.getChainDepth() + 1;
        }

        StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
        startReq.setVersionNumber(versionNumber);
        startReq.setInput(input);

        WorkflowExecutionResponse child = parentExecutionId != null
                ? workflowService.startChainedExecution(
                        targetWorkflowId,
                        startReq,
                        userId,
                        idempotencyKey,
                        parentExecutionId,
                        nextDepth
                )
                : workflowService.startTriggeredExecution(
                        targetWorkflowId,
                        startReq,
                        userId,
                        false,
                        idempotencyKey,
                        "WORKFLOW_CHAIN"
                );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("childExecutionId", child.getId());
        body.put("workflowId", targetWorkflowId);
        body.put("parentExecutionId", child.getParentExecutionId());
        body.put("chainDepth", child.getChainDepth());
        body.put("status", child.getStatus());
        body.put("versionNumber", child.getVersionNumber());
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
