package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * Internal service-to-service HTTP_CALL governance authorization endpoint (WS-3R).
 * Protected by constant-time {@code X-Service-Auth} + {@code X-User-Id} in {@code UserContextFilter}.
 * Never trusts client-supplied userId, currentGeneration, or approved flags.
 */
@RestController
@RequestMapping("/api/v1/internal/http-governance")
@RequiredArgsConstructor
@Slf4j
public class InternalHttpGovernanceController {

    private final HttpCallGovernanceService governanceService;
    private final WorkflowExecutionRepository executionRepository;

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

        // Derive authoritative ownership and execution generation strictly from DB
        WorkflowExecution execution = executionRepository.findById(req.executionId()).orElse(null);
        if (execution == null || execution.getWorkflow() == null
                || !Objects.equals(execution.getWorkflow().getId(), req.workflowId())
                || !Objects.equals(execution.getWorkflow().getUserId(), userId)) {
            return deny(HttpStatus.FORBIDDEN, "DENY_WORKFLOW_OWNERSHIP",
                    "Workflow execution does not belong to authenticated principal");
        }

        Long currentGeneration = execution.getExecutionGeneration() != null
                ? execution.getExecutionGeneration()
                : 1L;

        HttpCallGovernanceService.HttpGovernanceContext ctx =
                new HttpCallGovernanceService.HttpGovernanceContext(
                        req.orgKey(),
                        userId,
                        req.missionId(),
                        req.workflowId(),
                        req.executionId(),
                        req.taskKey(),
                        req.method(),
                        req.url(),
                        req.body(),
                        req.secretRefs() != null ? req.secretRefs() : List.of(),
                        req.expectedGeneration(),
                        currentGeneration
                );

        try {
            if (req.approvalWaitId() == null) {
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

            var auth = governanceService.authorizeAndConsumeForExecution(ctx, req.approvalWaitId());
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

    private boolean isConflictCode(String code) {
        if (code == null) return false;
        return code.contains("CONCURRENT")
                || code.contains("ALREADY_CONSUMED")
                || code.contains("STALE_GENERATION")
                || code.contains("POLICY_VERSION_CHANGED")
                || code.contains("HASH_MISMATCH")
                || code.contains("UNBOUND");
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
