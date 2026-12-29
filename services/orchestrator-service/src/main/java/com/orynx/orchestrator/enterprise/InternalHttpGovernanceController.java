package com.orynx.orchestrator.enterprise;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.org.persistence.MissionEntity;
import com.orynx.orchestrator.agent.org.persistence.MissionEntityRepository;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Internal service-to-service HTTP_CALL governance authorization endpoint (WS-3R / WS-3R.1).
 * Protected by constant-time {@code X-Service-Auth} + {@code X-User-Id} in {@code UserContextFilter}.
 * Derives principal, ownership, mission, generation, and approved wait reference from authoritative DB state.
 */
@RestController
@RequestMapping("/api/v1/internal/http-governance")
@Slf4j
public class InternalHttpGovernanceController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpCallGovernanceService governanceService;
    private final WorkflowExecutionRepository executionRepository;
    private final HumanWaitRepository humanWaitRepository;
    private final MissionEntityRepository missionRepository;

    @Autowired
    public InternalHttpGovernanceController(
            HttpCallGovernanceService governanceService,
            WorkflowExecutionRepository executionRepository,
            @Autowired(required = false) HumanWaitRepository humanWaitRepository,
            @Autowired(required = false) MissionEntityRepository missionRepository
    ) {
        this.governanceService = governanceService;
        this.executionRepository = executionRepository;
        this.humanWaitRepository = humanWaitRepository;
        this.missionRepository = missionRepository;
    }

    public InternalHttpGovernanceController(
            HttpCallGovernanceService governanceService,
            WorkflowExecutionRepository executionRepository
    ) {
        this(governanceService, executionRepository, null, null);
    }

    public record HttpGovernanceAuthorizeRequest(
            String orgKey,
            Long missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            Long expectedGeneration,
            Long approvalWaitId,
            String method,
            String url,
            String body,
            List<String> secretRefs
    ) {}

    @PostMapping("/authorize")
    public ResponseEntity<Map<String, Object>> authorize(@RequestBody HttpGovernanceAuthorizeRequest req) {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Authenticated tenant context is required");
        }
        if (req == null || req.workflowId() == null || req.executionId() == null
                || req.taskKey() == null || req.taskKey().isBlank()) {
            return deny(HttpStatus.BAD_REQUEST, "DENY_INVALID_REQUEST",
                    "workflowId, executionId, and taskKey are required");
        }

        // Derive authoritative ownership, status, and execution generation strictly from DB
        WorkflowExecution execution = executionRepository.findById(req.executionId()).orElse(null);
        if (execution == null || execution.getWorkflow() == null
                || !Objects.equals(execution.getWorkflow().getId(), req.workflowId())
                || !Objects.equals(execution.getWorkflow().getUserId(), userId)) {
            return deny(HttpStatus.FORBIDDEN, "DENY_WORKFLOW_OWNERSHIP",
                    "Workflow execution does not belong to authenticated principal");
        }

        if (execution.getStatus() == WorkflowStatus.CANCELLED
                || execution.getStatus() == WorkflowStatus.COMPLETED
                || execution.getStatus() == WorkflowStatus.FAILED) {
            return deny(HttpStatus.CONFLICT, "DENY_EXECUTION_NOT_ACTIVE",
                    "Workflow execution is in terminal state " + execution.getStatus());
        }

        Long authoritativeMissionId = req.missionId();
        Long workflowOrgRefId = execution.getWorkflow().getOrgRefId();
        if (missionRepository != null) {
            MissionEntity mission = missionRepository.findFirstByWorkflowIdOrderByIdDesc(req.workflowId()).orElse(null);
            if (mission != null) {
                if (req.missionId() != null && !Objects.equals(req.missionId(), mission.getId())) {
                    return deny(HttpStatus.FORBIDDEN, "DENY_MISSION_MISMATCH",
                            "Requested missionId does not match persisted workflow mission");
                }
                if (workflowOrgRefId != null && mission.getOrgRefId() != null
                        && !Objects.equals(workflowOrgRefId, mission.getOrgRefId())) {
                    return deny(HttpStatus.FORBIDDEN, "DENY_MISSION_ORG_MISMATCH",
                            "Mission organization does not match authoritative workflow organization");
                }
                if (workflowOrgRefId == null && mission.getOrgRefId() != null) {
                    workflowOrgRefId = mission.getOrgRefId();
                }
                authoritativeMissionId = mission.getId();
            }
        }

        Long currentGeneration = execution.getExecutionGeneration() != null
                ? execution.getExecutionGeneration()
                : 1L;

        HttpCallGovernanceService.HttpGovernanceContext ctx =
                new HttpCallGovernanceService.HttpGovernanceContext(
                        req.orgKey(),
                        userId,
                        authoritativeMissionId,
                        req.workflowId(),
                        req.executionId(),
                        req.taskKey(),
                        req.method(),
                        req.url(),
                        req.body(),
                        req.secretRefs() != null ? req.secretRefs() : List.of(),
                        req.expectedGeneration(),
                        currentGeneration,
                        workflowOrgRefId
                );

        // Recover authoritative APPROVED server-bound HTTP_CALL wait from DB when caller omits approvalWaitId.
        // Includes already-consumed APPROVED waits so duplicate delivery returns 409 DENY_APPROVAL_ALREADY_CONSUMED.
        Long effectiveApprovalWaitId = req.approvalWaitId();
        if (effectiveApprovalWaitId == null && humanWaitRepository != null) {
            HumanWait approvedWait = humanWaitRepository
                    .findByExecutionIdAndTaskKeyAndStatus(execution.getId(), req.taskKey(), HumanWaitStatus.APPROVED)
                    .orElse(null);
            if (approvedWait != null
                    && Objects.equals(approvedWait.getUserId(), userId)
                    && Objects.equals(approvedWait.getWorkflowId(), req.workflowId())
                    && approvedWait.getWaitType() == HumanWaitType.APPROVAL
                    && isServerBoundHttpWait(approvedWait)) {
                effectiveApprovalWaitId = approvedWait.getId();
            }
        }

        try {
            if (effectiveApprovalWaitId == null) {
                var prep = governanceService.prepareOrRequestApproval(ctx);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("authorized", prep.authorizedImmediately());
                body.put("approvalRequired", prep.approvalRequired());
                body.put("decision", prep.decision());
                body.put("actionHash", prep.actionHash());
                body.put("policyVersion", prep.policyVersion());
                body.put("safeSummary", prep.safeSummary());
                HttpStatus status = prep.approvalRequired() ? HttpStatus.ACCEPTED : HttpStatus.OK;
                return ResponseEntity.status(status).body(body);
            }

            var auth = governanceService.authorizeAndConsumeForExecution(ctx, effectiveApprovalWaitId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("authorized", auth.authorized());
            body.put("approvalRequired", false);
            body.put("decision", "AUTHORIZED");
            body.put("actionHash", auth.actionHash());
            body.put("policyVersion", auth.policyVersion());
            body.put("consumedWaitId", auth.consumedWaitId());
            return ResponseEntity.ok(body);
        } catch (HttpGovernanceException ex) {
            String code = ex.getDecisionCode();
            HttpStatus status = isConflictCode(code) ? HttpStatus.CONFLICT : HttpStatus.FORBIDDEN;
            return deny(status, code, ex.getMessage());
        } catch (IllegalArgumentException ex) {
            return deny(HttpStatus.BAD_REQUEST, "DENY_INVALID_REQUEST", ex.getMessage());
        } catch (Exception ex) {
            log.warn("Internal HTTP governance authorization failed: type={}", ex.getClass().getSimpleName());
            return deny(HttpStatus.SERVICE_UNAVAILABLE, "DENY_GOVERNANCE_ERROR",
                    "Governance authorization unavailable");
        }
    }

    private boolean isServerBoundHttpWait(HumanWait wait) {
        String json = wait.getDecisionPayloadJson();
        if (json == null || json.isBlank()) {
            return false;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = MAPPER.readValue(json, Map.class);
            return "HTTP_CALL".equals(String.valueOf(map.get("approvedOperation")))
                    && map.get("approvedActionHash") != null
                    && !String.valueOf(map.get("approvedActionHash")).isBlank();
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean isConflictCode(String code) {
        if (code == null) return false;
        return code.contains("CONCURRENT")
                || code.contains("ALREADY_CONSUMED")
                || code.contains("STALE_GENERATION")
                || code.contains("POLICY_VERSION_CHANGED")
                || code.contains("PENDING_POLICY_CONFLICT")
                || code.contains("PENDING_ACTION_CONFLICT")
                || code.contains("HASH_MISMATCH")
                || code.contains("UNBOUND")
                || code.contains("EXECUTION_NOT_ACTIVE");
    }

    private ResponseEntity<Map<String, Object>> deny(HttpStatus status, String decision, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authorized", false);
        body.put("approvalRequired", false);
        body.put("decision", decision);
        body.put("reason", reason != null ? reason : "Denied by governance policy");
        return ResponseEntity.status(status).body(body);
    }
}
