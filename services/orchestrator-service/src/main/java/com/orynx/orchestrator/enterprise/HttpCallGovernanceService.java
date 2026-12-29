package com.orynx.orchestrator.enterprise;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.HttpPolicyCheckRequest;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.HttpPolicyCheckResponse;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseOrganizationEntity;
import com.orynx.orchestrator.enterprise.persistence.EnterpriseOrganizationRepository;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.secrets.SecretService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.*;

/**
 * Orchestrator-side authoritative governance & HITL gate for HTTP_CALL (WS-3C/3D/3E/3F).
 * Reuses EnterpriseService, HumanWaitRepository (Phase 12C atomic CAS), SecretService (WS-2),
 * and mandatory EnterpriseAuditEvent persistence.
 *
 * Guarantees single-use authorization and no unauthorized dispatch (NOT exactly-once external delivery).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class HttpCallGovernanceService {

    public static final String OPERATION_HTTP_CALL = "HTTP_CALL";
    private static final long DEFAULT_APPROVAL_TTL_MS = 3_600_000L; // 1 hour
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final EnterpriseService enterpriseService;
    private final EnterpriseOrganizationRepository orgRepository;
    private final HumanWaitRepository humanWaitRepository;
    private final SecretService secretService;

    @Value("${spring.profiles.active:}")
    private String activeProfiles = "";

    private Clock clock = Clock.systemUTC();

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    void setActiveProfiles(String activeProfiles) {
        this.activeProfiles = activeProfiles != null ? activeProfiles : "";
    }

    public record HttpGovernanceContext(
            String orgKey,
            Long userId,
            Long missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String method,
            String url,
            String body,
            List<String> secretRefs,
            Long expectedGeneration,
            Long currentGeneration,
            Long workflowOrgRefId
    ) {
        public HttpGovernanceContext(
                String orgKey,
                Long userId,
                Long missionId,
                Long workflowId,
                Long executionId,
                String taskKey,
                String method,
                String url,
                String body,
                List<String> secretRefs,
                Long expectedGeneration,
                Long currentGeneration
        ) {
            this(orgKey, userId, missionId, workflowId, executionId, taskKey,
                    method, url, body, secretRefs, expectedGeneration, currentGeneration, null);
        }
    }

    public record GovernancePreparationResult(
            boolean authorizedImmediately,
            boolean approvalRequired,
            String decision,
            String actionHash,
            long policyVersion,
            String safeSummary
    ) {}

    public record GovernanceAuthorizationResult(
            boolean authorized,
            String actionHash,
            long policyVersion,
            Long consumedWaitId
    ) {}

    @Transactional
    public GovernancePreparationResult prepareOrRequestApproval(HttpGovernanceContext ctx) {
        validateContext(ctx);
        Long existingPendingOrgId = findExistingBoundOrgId(ctx.executionId(), ctx.taskKey(), HumanWaitStatus.PENDING);
        EnterpriseOrganizationEntity org = enterpriseService.resolveAuthoritativeOrgForWorkflow(
                ctx.userId(), ctx.workflowOrgRefId(), ctx.orgKey(), existingPendingOrgId);
        validateSecretsOwnedAndActive(ctx.userId(), ctx.secretRefs());

        long policyVersion = enterpriseService.getPolicyVersionForOrg(org.getId());
        HttpActionCanonicalizer.CanonicalHttpAction canonical = HttpActionCanonicalizer.canonicalize(
                new HttpActionCanonicalizer.HttpActionInput(
                        org.getId(), ctx.userId(), ctx.missionId(), ctx.workflowId(),
                        ctx.executionId(), ctx.taskKey(), ctx.method(), ctx.url(),
                        ctx.body(), ctx.secretRefs(), policyVersion
                )
        );
        String safeSummary = HttpActionCanonicalizer.buildSafeSummary(canonical, ctx.workflowId(), ctx.taskKey());

        HttpPolicyCheckResponse policyRes = enterpriseService.evaluateHttpPolicyInternal(
                ctx.userId(), org.getOrgKey(),
                new HttpPolicyCheckRequest(canonical.method(), ctx.url()),
                ctx.missionId(), ctx.workflowId(), ctx.executionId(), ctx.taskKey(),
                canonical.actionHash(), isProductionLike()
        );
        if (!policyRes.allowed()) {
            throw new HttpGovernanceException(policyRes.decision(), policyRes.reason());
        }

        if (policyRes.approvalRequired()) {
            long nowMs = clock.millis();
            int inserted = humanWaitRepository.insertPendingIfAbsent(
                    ctx.userId(),
                    ctx.workflowId(),
                    ctx.executionId(),
                    ctx.taskKey(),
                    HumanWaitType.APPROVAL.name(),
                    safeSummary,
                    null,
                    nowMs + DEFAULT_APPROVAL_TTL_MS,
                    nowMs
            );
            String pendingBindingJson = buildPendingBindingJson(
                    org.getId(), canonical.actionHash(), policyRes.policyVersion(), ctx.currentGeneration()
            );
            humanWaitRepository.findByExecutionIdAndTaskKeyAndStatus(
                    ctx.executionId(), ctx.taskKey(), HumanWaitStatus.PENDING
            ).ifPresent(pendingWait -> {
                String existingJson = pendingWait.getDecisionPayloadJson();
                if (inserted > 0 || existingJson == null || existingJson.isBlank()) {
                    pendingWait.setDecisionPayloadJson(pendingBindingJson);
                    pendingWait.setUpdatedAt(nowMs);
                    humanWaitRepository.saveAndFlush(pendingWait);
                } else {
                    Map<String, Object> existing = parseJsonMap(existingJson);
                    Object prevHash = existing.get("approvedActionHash");
                    Object prevPolicy = existing.get("approvedPolicyVersion");
                    if (prevHash != null && !canonical.actionHash().equals(String.valueOf(prevHash))) {
                        throw new HttpGovernanceException("DENY_PENDING_ACTION_CONFLICT",
                                "Pending approval is bound to a different HTTP_CALL action");
                    }
                    if (prevPolicy != null && !String.valueOf(policyRes.policyVersion()).equals(String.valueOf(prevPolicy))) {
                        throw new HttpGovernanceException("DENY_PENDING_POLICY_CONFLICT",
                                "Enterprise policy changed while approval was pending");
                    }
                }
            });
            enterpriseService.appendMandatoryHttpAudit(
                    org.getId(), ctx.userId(), null,
                    inserted > 0 ? "HTTP_APPROVAL_REQUESTED" : "HTTP_APPROVAL_REUSED_PENDING",
                    ctx.taskKey(), "PENDING", "APPROVAL_REQUIRED",
                    canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                    policyRes.policyVersion(), canonical.actionHash(), null,
                    ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
            );
            return new GovernancePreparationResult(
                    false, true, "APPROVAL_REQUIRED", canonical.actionHash(),
                    policyRes.policyVersion(), safeSummary
            );
        }

        enterpriseService.appendMandatoryHttpAudit(
                org.getId(), ctx.userId(), null, "HTTP_EXECUTION_AUTHORIZED",
                ctx.taskKey(), "ALLOW", "ALLOW_NO_APPROVAL_REQUIRED",
                canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                policyRes.policyVersion(), canonical.actionHash(), null,
                ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
        );
        return new GovernancePreparationResult(
                true, false, "ALLOW", canonical.actionHash(),
                policyRes.policyVersion(), safeSummary
        );
    }

    /**
     * Strict server-side authorization and single-use atomic CAS approval consumption before HTTP dispatch.
     * Rolls back approval consumption if mandatory audit write fails.
     */
    @Transactional
    public GovernanceAuthorizationResult authorizeAndConsumeForExecution(
            HttpGovernanceContext ctx,
            Long approvalWaitId
    ) {
        validateContext(ctx);
        if (ctx.expectedGeneration() != null && ctx.currentGeneration() != null
                && !Objects.equals(ctx.expectedGeneration(), ctx.currentGeneration())) {
            throw new HttpGovernanceException("DENY_STALE_GENERATION",
                    "Stale execution generation cannot execute governed HTTP_CALL");
        }

        EnterpriseOrganizationEntity org = enterpriseService.resolveAuthoritativeOrgForWorkflow(
                ctx.userId(), ctx.workflowOrgRefId(), ctx.orgKey(), null);
        validateSecretsOwnedAndActive(ctx.userId(), ctx.secretRefs());

        long policyVersion = enterpriseService.getPolicyVersionForOrg(org.getId());
        HttpActionCanonicalizer.CanonicalHttpAction canonical = HttpActionCanonicalizer.canonicalize(
                new HttpActionCanonicalizer.HttpActionInput(
                        org.getId(), ctx.userId(), ctx.missionId(), ctx.workflowId(),
                        ctx.executionId(), ctx.taskKey(), ctx.method(), ctx.url(),
                        ctx.body(), ctx.secretRefs(), policyVersion
                )
        );

        HttpPolicyCheckResponse policyRes = enterpriseService.evaluateHttpPolicyInternal(
                ctx.userId(), org.getOrgKey(),
                new HttpPolicyCheckRequest(canonical.method(), ctx.url()),
                ctx.missionId(), ctx.workflowId(), ctx.executionId(), ctx.taskKey(),
                canonical.actionHash(), isProductionLike()
        );
        if (!policyRes.allowed()) {
            throw new HttpGovernanceException(policyRes.decision(), policyRes.reason());
        }

        if (!policyRes.approvalRequired()) {
            enterpriseService.appendMandatoryHttpAudit(
                    org.getId(), ctx.userId(), null, "HTTP_EXECUTION_AUTHORIZED",
                    ctx.taskKey(), "ALLOW", "ALLOW_NO_APPROVAL_REQUIRED",
                    canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                    policyRes.policyVersion(), canonical.actionHash(), null,
                    ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
            );
            return new GovernanceAuthorizationResult(true, canonical.actionHash(), policyRes.policyVersion(), null);
        }

        if (approvalWaitId == null) {
            enterpriseService.appendMandatoryHttpAudit(
                    org.getId(), ctx.userId(), null, "HTTP_EXECUTION_BLOCKED",
                    ctx.taskKey(), "DENY", "DENY_MISSING_APPROVAL",
                    canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                    policyRes.policyVersion(), canonical.actionHash(), null,
                    ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
            );
            throw new HttpGovernanceException("DENY_MISSING_APPROVAL",
                    "Mutating HTTP_CALL requires an approved human-in-the-loop wait");
        }

        long nowMs = clock.millis();
        HumanWait wait = humanWaitRepository.findByIdAndUserId(approvalWaitId, ctx.userId())
                .orElseThrow(() -> {
                    enterpriseService.appendMandatoryHttpAudit(
                            org.getId(), ctx.userId(), null, "HTTP_EXECUTION_BLOCKED",
                            ctx.taskKey(), "DENY", "DENY_APPROVAL_NOT_FOUND",
                            canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                            policyRes.policyVersion(), canonical.actionHash(), approvalWaitId,
                            ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
                    );
                    return new HttpGovernanceException("DENY_APPROVAL_NOT_FOUND", "Approval not found for principal");
                });

        if (wait.getWaitType() != HumanWaitType.APPROVAL
                || !Objects.equals(wait.getWorkflowId(), ctx.workflowId())
                || !Objects.equals(wait.getExecutionId(), ctx.executionId())
                || !Objects.equals(wait.getTaskKey(), ctx.taskKey())) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_SCOPE_MISMATCH",
                    "Approval does not belong to this workflow/execution/task");
        }

        if (wait.getStatus() != HumanWaitStatus.APPROVED) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_STATUS_" + wait.getStatus(),
                    "Approval is not in APPROVED state");
        }

        if (wait.getExpiresAt() != null && wait.getExpiresAt() <= nowMs) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_EXPIRED",
                    "Approval has expired");
        }

        Map<String, Object> decision = new LinkedHashMap<>(parseJsonMap(wait.getDecisionPayloadJson()));
        if (decision.get("consumedAt") != null) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_ALREADY_CONSUMED",
                    "Approval has already been consumed");
        }

        Object approvedOp = decision.get("approvedOperation");
        Object approvedHash = decision.get("approvedActionHash");
        Object approvedPolicyVer = decision.get("approvedPolicyVersion");
        Object approvedOrgId = decision.get("approvedOrgId");
        Object requestedGen = decision.get("requestedGeneration");
        if (approvedOp == null || !OPERATION_HTTP_CALL.equals(String.valueOf(approvedOp))
                || approvedHash == null || String.valueOf(approvedHash).isBlank()) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_UNBOUND",
                    "Strict action-hash binding rejected unbound approval");
        }
        if (approvedOrgId != null && !String.valueOf(org.getId()).equals(String.valueOf(approvedOrgId))) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_ORG_MISMATCH",
                    "Approval organization does not match current HTTP_CALL organization");
        }
        if (requestedGen != null && ctx.currentGeneration() != null) {
            try {
                long reqGen = Long.parseLong(String.valueOf(requestedGen));
                if (ctx.currentGeneration() < reqGen) {
                    throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_STALE_GENERATION",
                            "Execution generation predates the approved HTTP_CALL request");
                }
            } catch (NumberFormatException nfe) {
                throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_CORRUPT_APPROVAL_PAYLOAD",
                        "Invalid requestedGeneration binding in approval payload");
            }
        }
        if (approvedPolicyVer == null || !String.valueOf(policyRes.policyVersion()).equals(String.valueOf(approvedPolicyVer))) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_POLICY_VERSION_CHANGED",
                    "Enterprise policy changed after approval; re-approval required");
        }
        if (!canonical.actionHash().equals(String.valueOf(approvedHash))) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_ACTION_HASH_MISMATCH",
                    "Approved action hash does not match current HTTP_CALL request");
        }

        decision.put("consumedAt", nowMs);
        decision.put("consumedOperation", OPERATION_HTTP_CALL);
        decision.put("consumedActionHash", canonical.actionHash());
        decision.put("consumedPolicyVersion", policyRes.policyVersion());
        long expectedVersion = wait.getVersion() != null ? wait.getVersion() : 0L;

        int updated = humanWaitRepository.consumeApprovedWaitAtomically(
                wait.getId(), ctx.userId(), expectedVersion, writeJson(decision), nowMs
        );
        if (updated != 1) {
            throw blockWithAudit(org.getId(), ctx, canonical, approvalWaitId, "DENY_APPROVAL_CONCURRENT_CONSUME",
                    "Approval was concurrently consumed, revoked, or modified");
        }

        enterpriseService.appendMandatoryHttpAudit(
                org.getId(), ctx.userId(), null, "HTTP_APPROVAL_CONSUMED",
                ctx.taskKey(), "ALLOW", "AUTHORIZED",
                canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                policyRes.policyVersion(), canonical.actionHash(), approvalWaitId,
                ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
        );
        return new GovernanceAuthorizationResult(true, canonical.actionHash(), policyRes.policyVersion(), approvalWaitId);
    }

    private void validateSecretsOwnedAndActive(Long userId, List<String> secretRefs) {
        if (secretRefs == null || secretRefs.isEmpty()) {
            return;
        }
        for (String ref : secretRefs) {
            if (ref == null || ref.isBlank()) {
                continue;
            }
            if (!secretService.existsForUser(userId, ref.trim())) {
                throw new HttpGovernanceException("DENY_SECRET_UNAVAILABLE",
                        "Referenced secret is missing, expired, revoked, or not owned by principal");
            }
        }
    }

    private HttpGovernanceException blockWithAudit(
            Long orgId, HttpGovernanceContext ctx, HttpActionCanonicalizer.CanonicalHttpAction canonical,
            Long approvalId, String code, String msg
    ) {
        enterpriseService.appendMandatoryHttpAudit(
                orgId, ctx.userId(), null, "HTTP_EXECUTION_BLOCKED",
                ctx.taskKey(), "DENY", code,
                canonical.method(), canonical.normalizedHost(), canonical.effectivePort(),
                canonical.policyVersion() != null ? canonical.policyVersion() : 0L,
                canonical.actionHash(), approvalId,
                ctx.missionId(), ctx.workflowId(), ctx.executionId(), canonical.sortedSecretRefs()
        );
        return new HttpGovernanceException(code, msg);
    }

    private Long findExistingBoundOrgId(Long executionId, String taskKey, HumanWaitStatus status) {
        if (executionId == null || taskKey == null) {
            return null;
        }
        HumanWait existing = humanWaitRepository
                .findByExecutionIdAndTaskKeyAndStatus(executionId, taskKey, status)
                .orElse(null);
        if (existing == null || existing.getDecisionPayloadJson() == null || existing.getDecisionPayloadJson().isBlank()) {
            return null;
        }
        Map<String, Object> parsed = parseJsonMap(existing.getDecisionPayloadJson());
        Object rawOrgId = parsed.get("approvedOrgId");
        if (rawOrgId == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(rawOrgId));
        } catch (NumberFormatException nfe) {
            throw new HttpGovernanceException("DENY_CORRUPT_APPROVAL_PAYLOAD",
                    "Invalid approvedOrgId binding in pending approval payload");
        }
    }

    private void validateContext(HttpGovernanceContext ctx) {
        if (ctx == null || ctx.userId() == null || ctx.userId() <= 0) {
            throw new HttpGovernanceException("DENY_INVALID_CONTEXT", "Authenticated user context is required");
        }
        if (ctx.workflowId() == null || ctx.executionId() == null || ctx.taskKey() == null || ctx.taskKey().isBlank()) {
            throw new HttpGovernanceException("DENY_INVALID_CONTEXT", "workflowId, executionId, and taskKey are required");
        }
    }

    private boolean isProductionLike() {
        String p = activeProfiles == null ? "" : activeProfiles.toLowerCase(Locale.ROOT);
        return p.contains("prod") || p.contains("staging");
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            throw new HttpGovernanceException("DENY_CORRUPT_APPROVAL_PAYLOAD", "Approval payload could not be parsed");
        }
    }

    private String buildPendingBindingJson(Long orgId, String actionHash, long policyVersion, Long requestedGeneration) {
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("approvedOperation", OPERATION_HTTP_CALL);
        binding.put("approvedActionHash", actionHash);
        binding.put("approvedPolicyVersion", policyVersion);
        binding.put("approvedOrgId", orgId);
        if (requestedGeneration != null) {
            binding.put("requestedGeneration", requestedGeneration);
        }
        binding.put("approvalBindingSource", "SERVER_GOVERNANCE");
        return writeJson(binding);
    }

    private String writeJson(Map<String, Object> map) {
        try {
            return MAPPER.writeValueAsString(map);
        } catch (Exception ex) {
            throw new HttpGovernanceException("DENY_SERIALIZATION_ERROR", "Failed to serialize approval consumption");
        }
    }
}
