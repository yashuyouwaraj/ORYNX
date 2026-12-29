package com.orynx.orchestrator.enterprise;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Phase 8 Enterprise Platform Service: organizations, workspaces, deny-by-default RBAC,
 * AI model policies, idempotent usage metering, and enterprise audit trail.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EnterpriseService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern AUDIT_SECRET_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+[A-Za-z0-9._\\-+/=]+|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?:api[_-]?key|password|secret|token)\\s*[:=]\\s*\\S+)"
    );

    private static final Map<EnterpriseRole, Set<EnterprisePermission>> ROLE_PERMISSIONS = Map.ofEntries(
            Map.entry(EnterpriseRole.PLATFORM_ADMIN, EnumSet.allOf(EnterprisePermission.class)),
            Map.entry(EnterpriseRole.ORGANIZATION_OWNER, EnumSet.allOf(EnterprisePermission.class)),
            Map.entry(EnterpriseRole.ORGANIZATION_ADMIN, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.MANAGE_WORKSPACES,
                    EnterprisePermission.MANAGE_MEMBERS, EnterprisePermission.MANAGE_POLICIES,
                    EnterprisePermission.MANAGE_CONNECTORS, EnterprisePermission.MANAGE_MISSIONS,
                    EnterprisePermission.OPERATE_AGENTS, EnterprisePermission.APPROVE_ACTIONS,
                    EnterprisePermission.VIEW_USAGE, EnterprisePermission.VIEW_AUDIT)),
            Map.entry(EnterpriseRole.WORKSPACE_ADMIN, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.MANAGE_WORKSPACES,
                    EnterprisePermission.MANAGE_MISSIONS, EnterprisePermission.OPERATE_AGENTS,
                    EnterprisePermission.VIEW_USAGE)),
            Map.entry(EnterpriseRole.SECURITY_ADMIN, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.MANAGE_POLICIES,
                    EnterprisePermission.MANAGE_CONNECTORS, EnterprisePermission.VIEW_AUDIT)),
            Map.entry(EnterpriseRole.BILLING_ADMIN, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.VIEW_USAGE)),
            Map.entry(EnterpriseRole.MISSION_MANAGER, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.MANAGE_MISSIONS,
                    EnterprisePermission.OPERATE_AGENTS)),
            Map.entry(EnterpriseRole.AGENT_OPERATOR, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.OPERATE_AGENTS)),
            Map.entry(EnterpriseRole.APPROVER, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.APPROVE_ACTIONS)),
            Map.entry(EnterpriseRole.AUDITOR, EnumSet.of(
                    EnterprisePermission.VIEW_ORG, EnterprisePermission.VIEW_AUDIT,
                    EnterprisePermission.VIEW_USAGE)),
            Map.entry(EnterpriseRole.MEMBER, EnumSet.of(EnterprisePermission.VIEW_ORG)),
            Map.entry(EnterpriseRole.VIEWER, EnumSet.of(EnterprisePermission.VIEW_ORG))
    );

    private final EnterpriseOrganizationRepository orgRepo;
    private final EnterpriseWorkspaceRepository workspaceRepo;
    private final EnterpriseMembershipRepository memberRepo;
    private final EnterprisePolicyRepository policyRepo;
    private final EnterpriseUsageRecordRepository usageRepo;
    private final EnterpriseAuditEventRepository auditRepo;

    @Transactional
    public OrgResponse createOrganization(Long userId, CreateOrgRequest req) {
        requireUserId(userId);
        if (req == null || isBlank(req.orgKey()) || isBlank(req.displayName())) {
            throw new AgentValidationException("orgKey and displayName are required");
        }
        String key = req.orgKey().trim().toLowerCase(Locale.ROOT);
        if (orgRepo.existsByOrgKey(key)) {
            throw new AgentValidationException("Organization already exists: " + key);
        }
        long now = System.currentTimeMillis();
        EnterpriseOrganizationEntity org = orgRepo.save(EnterpriseOrganizationEntity.builder()
                .orgKey(key)
                .displayName(req.displayName().trim())
                .ownerUserId(userId)
                .status(OrgStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());

        memberRepo.save(EnterpriseMembershipEntity.builder()
                .orgRefId(org.getId())
                .userId(userId)
                .role(EnterpriseRole.ORGANIZATION_OWNER)
                .status(MembershipStatus.ACTIVE)
                .createdAt(now)
                .updatedAt(now)
                .build());

        policyRepo.save(EnterprisePolicyEntity.builder()
                .orgRefId(org.getId())
                .updatedAt(now)
                .build());

        appendAudit(org.getId(), userId, EnterpriseRole.ORGANIZATION_OWNER,
                "ORG_CREATED", "ORGANIZATION", key, "ALLOW", "CREATED", req.correlationId());
        return toOrgResponse(org);
    }

    public record OrgListScope(boolean filterByOrgs, Set<Long> orgRefIds) {
        public static OrgListScope unfilteredLegacy() {
            return new OrgListScope(false, Set.of());
        }
    }

    /**
     * Resolves tenant-scoped list filtering for workflows/missions/delegations (Phase 2.1).
     * Explicit orgKey must exist, be ACTIVE, and have ACTIVE membership -> filters strictly to that org.
     * Omitted: 0 or 1 active org -> legacy-safe userId scope; >1 active orgs -> filters strictly
     * to the user's ACTIVE org IDs so ambiguous legacy NULL rows are never exposed.
     */
    @Transactional(readOnly = true)
    public OrgListScope resolveListScope(Long userId, String requestedOrgKey) {
        requireUserId(userId);
        if (!isBlank(requestedOrgKey)) {
            EnterpriseOrganizationEntity org = requireOrg(requestedOrgKey);
            if (org.getStatus() != OrgStatus.ACTIVE) {
                throw new UnauthorizedException("Organization is suspended: " + org.getOrgKey());
            }
            boolean activeMember = memberRepo.findByOrgRefIdAndUserId(org.getId(), userId)
                    .filter(m -> m.getStatus() == MembershipStatus.ACTIVE)
                    .isPresent();
            if (!activeMember) {
                throw new UnauthorizedException("User is not an active member of organization " + org.getOrgKey());
            }
            return new OrgListScope(true, Set.of(org.getId()));
        }
        List<EnterpriseMembershipEntity> active = memberRepo.findByUserIdAndStatus(userId, MembershipStatus.ACTIVE);
        if (active == null || active.size() <= 1) {
            return OrgListScope.unfilteredLegacy();
        }
        Set<Long> activeOrgIds = new LinkedHashSet<>();
        for (EnterpriseMembershipEntity m : active) {
            orgRepo.findById(m.getOrgRefId())
                    .filter(o -> o.getStatus() == OrgStatus.ACTIVE)
                    .ifPresent(o -> activeOrgIds.add(o.getId()));
        }
        return new OrgListScope(true, activeOrgIds);
    }

    @Transactional(readOnly = true)
    public List<MyOrgResponse> listMyOrganizations(Long userId) {
        requireUserId(userId);
        List<EnterpriseMembershipEntity> memberships = memberRepo.findByUserIdAndStatus(userId, MembershipStatus.ACTIVE);
        if (memberships == null || memberships.isEmpty()) {
            return List.of();
        }
        List<MyOrgResponse> out = new ArrayList<>();
        for (EnterpriseMembershipEntity m : memberships) {
            orgRepo.findById(m.getOrgRefId()).ifPresent(org -> out.add(new MyOrgResponse(
                    org.getId(), org.getOrgKey(), org.getDisplayName(),
                    org.getStatus(), m.getRole(), org.getUpdatedAt()
            )));
        }
        out.sort(Comparator.comparing(MyOrgResponse::orgKey));
        return out;
    }

    /**
     * Resolves organization ownership when creating a new workflow or mission (Phase 2).
     * Explicit orgKey must exist, be ACTIVE, and have ACTIVE membership for userId.
     * When omitted: 0 active orgs -> null (legacy non-org resource); 1 active org -> that org
     * (if ACTIVE); >1 active orgs -> fail closed requiring explicit orgKey.
     */
    @Transactional(readOnly = true)
    public Long resolveOrgForCreate(Long userId, String requestedOrgKey) {
        requireUserId(userId);
        if (!isBlank(requestedOrgKey)) {
            EnterpriseOrganizationEntity org = requireOrg(requestedOrgKey);
            if (org.getStatus() != OrgStatus.ACTIVE) {
                throw new UnauthorizedException("Organization is suspended: " + org.getOrgKey());
            }
            boolean activeMember = memberRepo.findByOrgRefIdAndUserId(org.getId(), userId)
                    .filter(m -> m.getStatus() == MembershipStatus.ACTIVE)
                    .isPresent();
            if (!activeMember) {
                throw new UnauthorizedException("User is not an active member of organization " + org.getOrgKey());
            }
            return org.getId();
        }
        List<EnterpriseMembershipEntity> active = memberRepo.findByUserIdAndStatus(userId, MembershipStatus.ACTIVE);
        if (active == null || active.isEmpty()) {
            return null;
        }
        if (active.size() > 1) {
            throw new AgentValidationException(
                    "orgKey is required when user belongs to multiple active organizations");
        }
        EnterpriseOrganizationEntity org = orgRepo.findById(active.get(0).getOrgRefId())
                .orElseThrow(() -> new AgentValidationException("Active membership organization not found"));
        if (org.getStatus() != OrgStatus.ACTIVE) {
            throw new UnauthorizedException("Organization is suspended: " + org.getOrgKey());
        }
        return org.getId();
    }

    /**
     * Verifies caller holds active membership in an organization-owned resource (Phase 2).
     */
    @Transactional(readOnly = true)
    public void verifyOrgAccess(Long userId, Long orgRefId, boolean requireActiveOrg) {
        if (orgRefId == null) {
            return;
        }
        requireUserId(userId);
        EnterpriseOrganizationEntity org = orgRepo.findById(orgRefId)
                .orElseThrow(() -> new UnauthorizedException("Resource organization not found"));
        if (requireActiveOrg && org.getStatus() != OrgStatus.ACTIVE) {
            throw new UnauthorizedException("Organization is suspended: " + org.getOrgKey());
        }
        boolean activeMember = memberRepo.findByOrgRefIdAndUserId(orgRefId, userId)
                .filter(m -> m.getStatus() == MembershipStatus.ACTIVE)
                .isPresent();
        if (!activeMember) {
            throw new UnauthorizedException("User is not an active member of organization " + org.getOrgKey());
        }
    }

    /**
     * Derives authoritative organization for a workflow during HTTP governance (Phase 2).
     * When workflowOrgRefId is persisted, it is the sole authority (unblocks multi-org users)
     * while verifying ACTIVE org status, ACTIVE membership, and optional assertedOrgKey match.
     * Legacy rows with workflowOrgRefId == null fall back strictly to single-active-org resolution.
     */
    @Transactional(readOnly = true)
    public EnterpriseOrganizationEntity resolveAuthoritativeOrgForWorkflow(
            Long userId,
            Long workflowOrgRefId,
            String assertedOrgKey,
            Long existingBoundOrgId
    ) {
        if (workflowOrgRefId == null) {
            return resolveAuthoritativeOrgForUser(userId, assertedOrgKey, existingBoundOrgId);
        }
        if (userId == null || userId <= 0) {
            throw new HttpGovernanceException("DENY_INVALID_CONTEXT", "Authenticated principal is required");
        }
        if (existingBoundOrgId != null && !Objects.equals(workflowOrgRefId, existingBoundOrgId)) {
            throw new HttpGovernanceException("DENY_APPROVAL_ORG_MISMATCH",
                    "Authoritative workflow organization does not match approval organization binding");
        }
        EnterpriseOrganizationEntity org = orgRepo.findById(workflowOrgRefId)
                .orElseThrow(() -> new HttpGovernanceException("DENY_ORG_NOT_FOUND",
                        "Authoritative workflow organization record not found"));
        if (org.getStatus() != OrgStatus.ACTIVE) {
            throw new HttpGovernanceException("DENY_ORG_SUSPENDED",
                    "Organization is suspended");
        }
        boolean activeMember = memberRepo.findByOrgRefIdAndUserId(workflowOrgRefId, userId)
                .filter(m -> m.getStatus() == MembershipStatus.ACTIVE)
                .isPresent();
        if (!activeMember) {
            throw new HttpGovernanceException("DENY_ORG_MEMBERSHIP_REQUIRED",
                    "Principal is not an active member of workflow organization");
        }
        if (!isBlank(assertedOrgKey) && !org.getOrgKey().equalsIgnoreCase(assertedOrgKey.trim())) {
            throw new HttpGovernanceException("DENY_ORG_MISMATCH",
                    "Asserted orgKey does not match authoritative workflow organization");
        }
        return org;
    }

    @Transactional(readOnly = true)
    public OrgResponse getOrganization(Long userId, String orgKey) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        requirePermission(org, userId, EnterprisePermission.VIEW_ORG, false);
        return toOrgResponse(org);
    }

    @Transactional
    public OrgResponse setOrganizationStatus(Long userId, String orgKey, OrgStatus status, String correlationId) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.MANAGE_ORG, false);
        org.setStatus(status);
        org.setUpdatedAt(System.currentTimeMillis());
        org = orgRepo.save(org);
        appendAudit(org.getId(), userId, actor.getRole(),
                status == OrgStatus.SUSPENDED ? "ORG_SUSPENDED" : "ORG_REACTIVATED",
                "ORGANIZATION", org.getOrgKey(), "SUCCESS", "ALLOWED", correlationId);
        return toOrgResponse(org);
    }

    @Transactional
    public WorkspaceResponse createWorkspace(Long userId, String orgKey, CreateWorkspaceRequest req) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.MANAGE_WORKSPACES, true);
        if (req == null || isBlank(req.workspaceKey()) || isBlank(req.displayName())) {
            throw new AgentValidationException("workspaceKey and displayName are required");
        }
        String wsKey = req.workspaceKey().trim().toLowerCase(Locale.ROOT);
        if (workspaceRepo.findByOrgRefIdAndWorkspaceKey(org.getId(), wsKey).isPresent()) {
            throw new AgentValidationException("Workspace already exists: " + wsKey);
        }
        long now = System.currentTimeMillis();
        EnterpriseWorkspaceEntity ws = workspaceRepo.save(EnterpriseWorkspaceEntity.builder()
                .orgRefId(org.getId())
                .workspaceKey(wsKey)
                .displayName(req.displayName().trim())
                .status("ACTIVE")
                .createdAt(now)
                .updatedAt(now)
                .build());
        appendAudit(org.getId(), userId, actor.getRole(),
                "WORKSPACE_CREATED", "WORKSPACE", wsKey, "SUCCESS", "ALLOWED", req.correlationId());
        return new WorkspaceResponse(org.getOrgKey(), ws.getWorkspaceKey(), ws.getDisplayName(), ws.getStatus(), ws.getUpdatedAt());
    }

    @Transactional(readOnly = true)
    public List<WorkspaceResponse> listWorkspaces(Long userId, String orgKey) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        requirePermission(org, userId, EnterprisePermission.VIEW_ORG, false);
        return workspaceRepo.findByOrgRefIdOrderByCreatedAtAsc(org.getId()).stream()
                .map(ws -> new WorkspaceResponse(org.getOrgKey(), ws.getWorkspaceKey(), ws.getDisplayName(), ws.getStatus(), ws.getUpdatedAt()))
                .toList();
    }

    @Transactional
    public MemberResponse assignMember(Long userId, String orgKey, AssignMemberRequest req) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.MANAGE_MEMBERS, true);
        if (req == null || req.targetUserId() == null || req.targetUserId() <= 0 || req.role() == null) {
            throw new AgentValidationException("targetUserId and role are required");
        }
        // Privilege escalation guard: only OWNER or PLATFORM_ADMIN can grant OWNER or PLATFORM_ADMIN
        if ((req.role() == EnterpriseRole.ORGANIZATION_OWNER || req.role() == EnterpriseRole.PLATFORM_ADMIN)
                && actor.getRole() != EnterpriseRole.ORGANIZATION_OWNER
                && actor.getRole() != EnterpriseRole.PLATFORM_ADMIN) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MEMBER_ASSIGN_DENIED", "MEMBERSHIP", String.valueOf(req.targetUserId()),
                    "DENIED", "PRIVILEGE_ESCALATION_BLOCKED", req.correlationId());
            throw new UnauthorizedException("Privilege escalation blocked: cannot assign " + req.role());
        }

        long now = System.currentTimeMillis();
        Optional<EnterpriseMembershipEntity> existingOpt = memberRepo.findByOrgRefIdAndUserId(org.getId(), req.targetUserId());
        MembershipStatus nextStatus = req.status() != null ? req.status() : MembershipStatus.ACTIVE;

        if (existingOpt.isPresent()) {
            EnterpriseMembershipEntity existing = existingOpt.get();
            boolean wasActiveOwner = existing.getRole() == EnterpriseRole.ORGANIZATION_OWNER
                    && existing.getStatus() == MembershipStatus.ACTIVE;
            boolean stillActiveOwner = req.role() == EnterpriseRole.ORGANIZATION_OWNER
                    && nextStatus == MembershipStatus.ACTIVE;
            if (wasActiveOwner && !stillActiveOwner) {
                long activeOwners = memberRepo.findByOrgRefIdOrderByCreatedAtAsc(org.getId()).stream()
                        .filter(mem -> mem.getRole() == EnterpriseRole.ORGANIZATION_OWNER && mem.getStatus() == MembershipStatus.ACTIVE)
                        .count();
                if (activeOwners <= 1) {
                    throw new AgentValidationException("Cannot remove or demote the last active organization owner");
                }
            }
        }

        EnterpriseMembershipEntity m = existingOpt
                .orElseGet(() -> EnterpriseMembershipEntity.builder()
                        .orgRefId(org.getId())
                        .userId(req.targetUserId())
                        .createdAt(now)
                        .build());
        m.setRole(req.role());
        m.setStatus(nextStatus);
        m.setUpdatedAt(now);
        m = memberRepo.save(m);
        appendAudit(org.getId(), userId, actor.getRole(),
                "MEMBER_ASSIGNED", "MEMBERSHIP", String.valueOf(req.targetUserId()),
                "SUCCESS", "ALLOWED", req.correlationId());
        return new MemberResponse(org.getOrgKey(), m.getUserId(), m.getRole(), m.getStatus(),
                permissionsFor(m.getRole()), m.getUpdatedAt());
    }

    public boolean canApproveAction(Long userId, String orgKey, Long actionCreatorUserId) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.APPROVE_ACTIONS, true);
        // Separation of duties: creator cannot self-approve sensitive actions
        return actionCreatorUserId == null || !Objects.equals(actor.getUserId(), actionCreatorUserId);
    }

    @Transactional
    public PolicyResponse updatePolicy(Long userId, String orgKey, UpdatePolicyRequest req) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.MANAGE_POLICIES, true);
        EnterprisePolicyEntity policy = policyRepo.findByOrgRefId(org.getId())
                .orElseGet(() -> EnterprisePolicyEntity.builder().orgRefId(org.getId()).build());
        if (req.allowedProviders() != null) policy.setAllowedProvidersJson(toJson(req.allowedProviders()));
        if (req.allowedModels() != null) policy.setAllowedModelsJson(toJson(req.allowedModels()));
        if (req.maxContextTokens() != null && req.maxContextTokens() > 0) policy.setMaxContextTokens(req.maxContextTokens());
        if (req.dailyTokenBudget() != null && req.dailyTokenBudget() > 0) policy.setDailyTokenBudget(req.dailyTokenBudget());
        if (req.requireApprovalExternalComms() != null) policy.setRequireApprovalExternalComms(req.requireApprovalExternalComms());
        if (req.requireApprovalProdDeploy() != null) policy.setRequireApprovalProdDeploy(req.requireApprovalProdDeploy());
        if (req.httpAllowedDomains() != null) policy.setHttpAllowedDomainsJson(toNormalizedDomainJson(req.httpAllowedDomains()));
        if (req.httpBlockedDomains() != null) policy.setHttpBlockedDomainsJson(toNormalizedDomainJson(req.httpBlockedDomains()));
        if (req.httpAllowedPorts() != null) policy.setHttpAllowedPortsJson(toValidatedPortJson(req.httpAllowedPorts()));
        if (req.httpAllowedMethods() != null) policy.setHttpAllowedMethodsJson(toValidatedMethodJson(req.httpAllowedMethods()));
        if (req.httpRequireApprovalMutating() != null) policy.setHttpRequireApprovalMutating(req.httpRequireApprovalMutating());
        if (req.httpApprovalExemptDomains() != null) policy.setHttpApprovalExemptDomainsJson(toNormalizedDomainJson(req.httpApprovalExemptDomains()));
        policy.setUpdatedAt(System.currentTimeMillis());
        policy = policyRepo.save(policy);
        appendAudit(org.getId(), userId, actor.getRole(),
                "POLICY_UPDATED", "POLICY", org.getOrgKey(), "SUCCESS", "ALLOWED", req.correlationId());
        return toPolicyResponse(org.getOrgKey(), policy);
    }

    /**
     * Derives authoritative single-organization identity from persisted ACTIVE memberships (WS-3R.2).
     * Never trusts user-supplied orgKey as authority; treats assertedOrgKey solely as an assertion
     * checked against the authoritative org. Fails closed on missing, ambiguous, inactive, or suspended orgs.
     */
    @Transactional(readOnly = true)
    public EnterpriseOrganizationEntity resolveAuthoritativeOrgForUser(
            Long userId,
            String assertedOrgKey,
            Long existingBoundOrgId
    ) {
        if (userId == null || userId <= 0) {
            throw new HttpGovernanceException("DENY_INVALID_CONTEXT", "Authenticated principal is required");
        }
        List<EnterpriseMembershipEntity> activeMemberships =
                memberRepo.findByUserIdAndStatus(userId, MembershipStatus.ACTIVE);
        if (activeMemberships == null || activeMemberships.isEmpty()) {
            throw new HttpGovernanceException("DENY_MISSING_ORG",
                    "Principal has no active organization membership");
        }
        if (activeMemberships.size() > 1) {
            throw new HttpGovernanceException("DENY_AMBIGUOUS_ORG",
                    "Principal belongs to multiple active organizations; unambiguous workflow org binding required");
        }

        Long authoritativeOrgId = activeMemberships.get(0).getOrgRefId();
        if (existingBoundOrgId != null && !Objects.equals(authoritativeOrgId, existingBoundOrgId)) {
            throw new HttpGovernanceException("DENY_APPROVAL_ORG_MISMATCH",
                    "Authoritative organization no longer matches approval organization binding");
        }

        EnterpriseOrganizationEntity org = orgRepo.findById(authoritativeOrgId)
                .orElseThrow(() -> new HttpGovernanceException("DENY_ORG_NOT_FOUND",
                        "Authoritative organization record not found"));
        if (org.getStatus() != OrgStatus.ACTIVE) {
            throw new HttpGovernanceException("DENY_ORG_SUSPENDED",
                    "Organization is suspended");
        }
        if (!isBlank(assertedOrgKey) && !org.getOrgKey().equalsIgnoreCase(assertedOrgKey.trim())) {
            throw new HttpGovernanceException("DENY_ORG_MISMATCH",
                    "Asserted orgKey does not match authoritative organization");
        }
        return org;
    }

    @Transactional
    public HttpPolicyCheckResponse evaluateHttpPolicy(Long userId, String orgKey, HttpPolicyCheckRequest req) {
        return evaluateHttpPolicyInternal(userId, orgKey, req, null, null, null, null, null, false);
    }

    HttpPolicyCheckResponse evaluateHttpPolicyInternal(
            Long userId,
            String orgKey,
            HttpPolicyCheckRequest req,
            Long missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String actionHash,
            boolean requireExplicitAllowlist
    ) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.VIEW_ORG, false);
        if (req == null || isBlank(req.method()) || isBlank(req.url())) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_INVALID_REQUEST",
                    null, null, null, 0L, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_INVALID_REQUEST",
                    "HTTP method and url are required", null, null, 0L);
        }

        EnterprisePolicyEntity policy = policyRepo.findByOrgRefId(org.getId()).orElse(null);
        long policyVersion = policy != null && policy.getVersion() != null ? policy.getVersion() : 0L;

        HttpActionCanonicalizer.CanonicalHttpAction parsed;
        try {
            parsed = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                    org.getId(), userId, missionId, workflowId, executionId, taskKey,
                    req.method(), req.url(), null, List.of(), policyVersion
            ));
        } catch (IllegalArgumentException ex) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_INVALID_URL_OR_METHOD",
                    req.method(), null, null, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_INVALID_URL_OR_METHOD",
                    ex.getMessage(), null, null, policyVersion);
        }

        String host = parsed.normalizedHost();
        int port = parsed.effectivePort();
        String method = parsed.method();

        // 1. Suspended org denies unconditionally
        if (org.getStatus() == OrgStatus.SUSPENDED) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_ORG_SUSPENDED",
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_ORG_SUSPENDED",
                    "Organization is suspended", host, port, policyVersion);
        }

        // Fail-closed: missing enterprise policy never silently authorizes mutating HTTP calls
        if (policy == null) {
            boolean mutating = HttpActionCanonicalizer.isMutatingMethod(method);
            String decision = mutating ? "DENY_MISSING_POLICY" : (requireExplicitAllowlist ? "DENY_ALLOWLIST_REQUIRED" : "ALLOW");
            boolean allowed = "ALLOW".equals(decision);
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, allowed ? "ALLOW" : "DENY", decision,
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(allowed, false, decision,
                    allowed ? "Read-only HTTP permitted under default policy" : "Enterprise policy is required for this HTTP operation",
                    host, port, policyVersion);
        }

        // 2. Explicit deny always overrides allow and approval exemptions
        List<String> blockedDomains = fromJsonList(policy.getHttpBlockedDomainsJson());
        if (matchesAnyDomain(host, blockedDomains)) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_BLOCKED_DOMAIN",
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_BLOCKED_DOMAIN",
                    "Destination domain is explicitly blocked by org policy", host, port, policyVersion);
        }

        // 3. Allowed ports check (cannot bypass WS-1 SSRF/port safety checks)
        List<Integer> allowedPorts = fromJsonIntList(policy.getHttpAllowedPortsJson());
        if (allowedPorts.isEmpty() || !allowedPorts.contains(port)) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_PORT",
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_PORT",
                    "Port " + port + " is not permitted by org HTTP policy", host, port, policyVersion);
        }

        // 4. Allowed methods check
        List<String> allowedMethods = fromJsonList(policy.getHttpAllowedMethodsJson()).stream()
                .map(s -> s.toUpperCase(Locale.ROOT)).toList();
        if (allowedMethods.isEmpty() || !allowedMethods.contains(method)) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_METHOD",
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_METHOD",
                    "HTTP method " + method + " is not permitted by org HTTP policy", host, port, policyVersion);
        }

        // 5. Explicit allowlist check (empty fails closed in prod/staging)
        List<String> allowedDomains = fromJsonList(policy.getHttpAllowedDomainsJson());
        if (allowedDomains.isEmpty()) {
            if (requireExplicitAllowlist) {
                appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                        "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_ALLOWLIST_REQUIRED",
                        method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
                return new HttpPolicyCheckResponse(false, false, "DENY_ALLOWLIST_REQUIRED",
                        "Explicit HTTP domain allowlist is required in production/staging", host, port, policyVersion);
            }
        } else if (!matchesAnyDomain(host, allowedDomains)) {
            appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                    "HTTP_POLICY_EVALUATED", taskKey, "DENY", "DENY_DOMAIN_NOT_ALLOWED",
                    method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
            return new HttpPolicyCheckResponse(false, false, "DENY_DOMAIN_NOT_ALLOWED",
                    "Destination domain is not in org HTTP allowlist", host, port, policyVersion);
        }

        // 6. Mutating operation approval requirement (POST/PUT/PATCH/DELETE)
        boolean mutating = HttpActionCanonicalizer.isMutatingMethod(method);
        boolean requireApproval = Boolean.TRUE.equals(policy.getHttpRequireApprovalMutating());
        List<String> exemptDomains = fromJsonList(policy.getHttpApprovalExemptDomainsJson());
        boolean approvalRequired = mutating && requireApproval && !matchesAnyDomain(host, exemptDomains);

        String decision = approvalRequired ? "APPROVAL_REQUIRED" : "ALLOW";
        appendMandatoryHttpAudit(org.getId(), userId, actor.getRole(),
                "HTTP_POLICY_EVALUATED", taskKey, "ALLOW", decision,
                method, host, port, policyVersion, actionHash, null, missionId, workflowId, executionId, List.of());
        return new HttpPolicyCheckResponse(true, approvalRequired, decision,
                approvalRequired ? "Human approval required for mutating HTTP operation" : "HTTP request permitted by org policy",
                host, port, policyVersion);
    }

    /**
     * Mandatory fail-closed audit write for HTTP governance decisions.
     * Never writes plaintext secrets, auth headers, full URLs, query strings, or bodies.
     */
    void appendMandatoryHttpAudit(
            Long orgRefId, Long userId, EnterpriseRole role, String action,
            String taskKey, String outcome, String decision,
            String method, String host, Integer port, long policyVersion,
            String actionHash, Long approvalId,
            Long missionId, Long workflowId, Long executionId, List<String> secretRefs
    ) {
        Map<String, Object> details = new LinkedHashMap<>();
        if (method != null) details.put("method", method);
        if (host != null) details.put("host", redactAuditText(host));
        if (port != null) details.put("port", port);
        details.put("policyVersion", policyVersion);
        if (actionHash != null) details.put("actionHash", actionHash);
        if (approvalId != null) details.put("approvalId", approvalId);
        if (missionId != null) details.put("missionId", missionId);
        if (workflowId != null) details.put("workflowId", workflowId);
        if (executionId != null) details.put("executionId", executionId);
        if (secretRefs != null && !secretRefs.isEmpty()) details.put("secretKeys", secretRefs);

        String detailsJson;
        try {
            detailsJson = MAPPER.writeValueAsString(details);
        } catch (Exception ex) {
            throw new HttpGovernanceException("AUDIT_SERIALIZATION_FAILED", "Failed to serialize mandatory HTTP governance audit", ex);
        }
        try {
            auditRepo.save(EnterpriseAuditEventEntity.builder()
                    .orgRefId(orgRefId)
                    .userId(userId)
                    .actorRole(role != null ? role.name() : null)
                    .action(action)
                    .resourceType("HTTP_CALL")
                    .resourceId(taskKey != null ? redactAuditText(taskKey) : null)
                    .outcome(outcome)
                    .policyDecision(decision)
                    .detailsJson(detailsJson)
                    .createdAt(System.currentTimeMillis())
                    .build());
        } catch (Exception ex) {
            throw new HttpGovernanceException("AUDIT_WRITE_FAILED", "Mandatory HTTP governance audit failed; execution blocked", ex);
        }
    }

    long getPolicyVersionForOrg(Long orgRefId) {
        return policyRepo.findByOrgRefId(orgRefId)
                .map(p -> p.getVersion() != null ? p.getVersion() : 0L)
                .orElse(0L);
    }

    private boolean matchesAnyDomain(String normalizedHost, List<String> rules) {
        for (String rule : rules) {
            if (isBlank(rule)) continue;
            String r = rule.trim().toLowerCase(Locale.ROOT);
            if (r.startsWith("*.")) {
                String suffix = r.substring(1);
                if (normalizedHost.endsWith(suffix) && normalizedHost.length() > suffix.length()) {
                    return true;
                }
            } else if (normalizedHost.equals(r)) {
                return true;
            }
        }
        return false;
    }

    private String toNormalizedDomainJson(List<String> items) {
        List<String> clean = items.stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .toList();
        return toJson(clean);
    }

    private String toValidatedPortJson(List<Integer> ports) {
        List<Integer> clean = new ArrayList<>();
        for (Integer p : ports) {
            if (p == null || p < 1 || p > 65535) {
                throw new AgentValidationException("Invalid HTTP policy port: must be 1..65535");
            }
            if (!clean.contains(p)) clean.add(p);
        }
        try {
            return MAPPER.writeValueAsString(clean);
        } catch (Exception ex) {
            throw new AgentValidationException("Failed to serialize allowed HTTP ports");
        }
    }

    private String toValidatedMethodJson(List<String> methods) {
        List<String> clean = new ArrayList<>();
        for (String m : methods) {
            String norm = HttpActionCanonicalizer.normalizeMethod(m);
            if (!clean.contains(norm)) clean.add(norm);
        }
        return toJson(clean);
    }

    @SuppressWarnings("unchecked")
    private List<Integer> fromJsonIntList(String json) {
        if (isBlank(json)) return List.of();
        try {
            List<Object> raw = MAPPER.readValue(json, List.class);
            List<Integer> out = new ArrayList<>();
            for (Object o : raw) {
                if (o instanceof Number n) out.add(n.intValue());
                else if (o != null) out.add(Integer.parseInt(o.toString().trim()));
            }
            return out;
        } catch (Exception ex) {
            return List.of();
        }
    }

    @Transactional
    public ModelPolicyCheckResponse evaluateModelPolicy(Long userId, String orgKey, ModelPolicyCheckRequest req) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        EnterpriseMembershipEntity actor = requirePermission(org, userId, EnterprisePermission.VIEW_ORG, false);
        if (req == null || isBlank(req.provider()) || isBlank(req.modelId())) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_INVALID_REQUEST", null);
            return new ModelPolicyCheckResponse(false, "DENY_INVALID_REQUEST", "Provider and modelId are required");
        }
        if (org.getStatus() == OrgStatus.SUSPENDED) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_ORG_SUSPENDED", null);
            return new ModelPolicyCheckResponse(false, "DENY_ORG_SUSPENDED", "Organization is suspended");
        }
        EnterprisePolicyEntity policy = policyRepo.findByOrgRefId(org.getId())
                .orElse(EnterprisePolicyEntity.builder().orgRefId(org.getId()).build());

        List<String> providers = fromJsonList(policy.getAllowedProvidersJson());
        if (!providers.isEmpty() && !providers.contains(req.provider().trim().toLowerCase(Locale.ROOT))) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_PROVIDER", null);
            return new ModelPolicyCheckResponse(false, "DENY_PROVIDER", "Provider not allowed by org policy: " + req.provider());
        }
        List<String> models = fromJsonList(policy.getAllowedModelsJson());
        if (!models.isEmpty() && !models.contains(req.modelId().trim())) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_MODEL", null);
            return new ModelPolicyCheckResponse(false, "DENY_MODEL", "Model not allowed by org policy: " + req.modelId());
        }
        if (req.requestedContextTokens() > policy.getMaxContextTokens()) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_CONTEXT_LIMIT", null);
            return new ModelPolicyCheckResponse(false, "DENY_CONTEXT_LIMIT",
                    "Requested context exceeds maxContextTokens=" + policy.getMaxContextTokens());
        }
        if (req.currentDailyTokensUsed() >= policy.getDailyTokenBudget()) {
            appendAudit(org.getId(), userId, actor.getRole(),
                    "MODEL_POLICY_DENIED", "POLICY", org.getOrgKey(), "DENIED", "DENY_TOKEN_BUDGET", null);
            return new ModelPolicyCheckResponse(false, "DENY_TOKEN_BUDGET",
                    "Daily token budget exhausted (" + policy.getDailyTokenBudget() + ")");
        }
        return new ModelPolicyCheckResponse(true, "ALLOW", "Model invocation permitted by organization policy");
    }

    @Transactional
    public boolean recordUsage(Long userId, String orgKey, RecordUsageRequest req) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        requirePermission(org, userId, EnterprisePermission.VIEW_ORG, false);
        if (req == null || isBlank(req.idempotencyKey())) {
            throw new AgentValidationException("idempotencyKey is required");
        }
        int inserted = usageRepo.insertIfAbsent(
                req.idempotencyKey().trim(),
                org.getId(),
                req.workspaceKey(),
                userId,
                req.sourceType() != null ? req.sourceType() : "MODEL",
                req.provider(),
                req.modelId(),
                req.promptTokens(),
                req.completionTokens(),
                req.estimatedCostUsd(),
                req.failed(),
                System.currentTimeMillis()
        );
        return inserted > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordKernelAudit(
            Long userId, String orgKey, String action,
            String resourceId, String outcome, String decision, String correlationId
    ) {
        if (isBlank(orgKey)) return;
        Optional<EnterpriseOrganizationEntity> orgOpt = orgRepo.findByOrgKey(orgKey.trim().toLowerCase(Locale.ROOT));
        if (orgOpt.isEmpty()) return;
        EnterpriseOrganizationEntity org = orgOpt.get();
        EnterpriseRole role = (userId != null && userId > 0)
                ? memberRepo.findByOrgRefIdAndUserId(org.getId(), userId)
                        .filter(mem -> mem.getStatus() == MembershipStatus.ACTIVE)
                        .map(EnterpriseMembershipEntity::getRole)
                        .orElse(null)
                : null;
        appendAudit(org.getId(), userId != null ? userId : 0L, role,
                action, "AI_KERNEL", resourceId, outcome, decision, correlationId);
    }

    @Transactional(readOnly = true)
    public UsageSummaryResponse getUsageSummary(Long userId, String orgKey) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        requirePermission(org, userId, EnterprisePermission.VIEW_USAGE, false);
        List<EnterpriseUsageRecordEntity> rows = usageRepo.findByOrgRefIdOrderByCreatedAtDesc(org.getId());
        long failed = 0, prompt = 0, completion = 0;
        double estCost = 0.0;
        for (EnterpriseUsageRecordEntity r : rows) {
            if (Boolean.TRUE.equals(r.getFailed())) failed++;
            if (r.getPromptTokens() != null) prompt += r.getPromptTokens();
            if (r.getCompletionTokens() != null) completion += r.getCompletionTokens();
            if (r.getEstimatedCostUsd() != null) estCost += r.getEstimatedCostUsd();
        }
        return new UsageSummaryResponse(org.getOrgKey(), rows.size(), failed, prompt, completion, estCost, true);
    }

    @Transactional(readOnly = true)
    public List<EnterpriseAuditResponse> listAuditEvents(Long userId, String orgKey) {
        EnterpriseOrganizationEntity org = requireOrg(orgKey);
        requirePermission(org, userId, EnterprisePermission.VIEW_AUDIT, false);
        return auditRepo.findByOrgRefIdOrderByCreatedAtDescIdDesc(org.getId()).stream()
                .map(a -> new EnterpriseAuditResponse(
                        a.getId(), org.getOrgKey(), a.getUserId(), a.getActorRole(),
                        a.getAction(), a.getResourceType(), a.getResourceId(),
                        a.getOutcome(), a.getPolicyDecision(), a.getCorrelationId(), a.getCreatedAt()
                ))
                .toList();
    }

    public static Set<EnterprisePermission> permissionsFor(EnterpriseRole role) {
        return ROLE_PERMISSIONS.getOrDefault(role, Set.of());
    }

    private EnterpriseOrganizationEntity requireOrg(String orgKey) {
        if (isBlank(orgKey)) throw new AgentValidationException("orgKey is required");
        return orgRepo.findByOrgKey(orgKey.trim().toLowerCase(Locale.ROOT))
                .orElseThrow(() -> new AgentValidationException("Organization not found: " + orgKey));
    }

    private EnterpriseMembershipEntity requirePermission(
            EnterpriseOrganizationEntity org, Long userId, EnterprisePermission permission, boolean requireActiveOrg
    ) {
        requireUserId(userId);
        if (requireActiveOrg && org.getStatus() == OrgStatus.SUSPENDED) {
            throw new UnauthorizedException("Organization is suspended: " + org.getOrgKey());
        }
        EnterpriseMembershipEntity m = memberRepo.findByOrgRefIdAndUserId(org.getId(), userId)
                .filter(mem -> mem.getStatus() == MembershipStatus.ACTIVE)
                .orElseThrow(() -> new UnauthorizedException("User is not an active member of organization " + org.getOrgKey()));
        if (!permissionsFor(m.getRole()).contains(permission)) {
            throw new UnauthorizedException("Forbidden: role " + m.getRole() + " lacks permission " + permission);
        }
        return m;
    }

    private void appendAudit(
            Long orgRefId, Long userId, EnterpriseRole role, String action,
            String resourceType, String resourceId, String outcome, String decision, String corrId
    ) {
        auditRepo.save(EnterpriseAuditEventEntity.builder()
                .orgRefId(orgRefId)
                .userId(userId)
                .actorRole(role != null ? role.name() : null)
                .action(action)
                .resourceType(resourceType)
                .resourceId(redactAuditText(resourceId))
                .outcome(outcome)
                .policyDecision(decision)
                .correlationId(redactAuditText(corrId))
                .createdAt(System.currentTimeMillis())
                .build());
    }

    private static String redactAuditText(String value) {
        if (value == null) return null;
        return AUDIT_SECRET_PATTERN.matcher(value).replaceAll("[REDACTED]");
    }

    private OrgResponse toOrgResponse(EnterpriseOrganizationEntity org) {
        return new OrgResponse(org.getOrgKey(), org.getDisplayName(), org.getOwnerUserId(), org.getStatus(), org.getUpdatedAt());
    }

    private PolicyResponse toPolicyResponse(String orgKey, EnterprisePolicyEntity p) {
        return new PolicyResponse(orgKey, fromJsonList(p.getAllowedProvidersJson()), fromJsonList(p.getAllowedModelsJson()),
                p.getMaxContextTokens(), p.getDailyTokenBudget(),
                Boolean.TRUE.equals(p.getRequireApprovalExternalComms()),
                Boolean.TRUE.equals(p.getRequireApprovalProdDeploy()),
                fromJsonList(p.getHttpAllowedDomainsJson()),
                fromJsonList(p.getHttpBlockedDomainsJson()),
                fromJsonIntList(p.getHttpAllowedPortsJson()),
                fromJsonList(p.getHttpAllowedMethodsJson()),
                !Boolean.FALSE.equals(p.getHttpRequireApprovalMutating()),
                fromJsonList(p.getHttpApprovalExemptDomainsJson()),
                p.getVersion() != null ? p.getVersion() : 0L,
                p.getUpdatedAt());
    }

    private String toJson(List<String> items) {
        try {
            return MAPPER.writeValueAsString(items.stream()
                    .filter(Objects::nonNull).map(String::trim).filter(s -> !s.isBlank()).toList());
        } catch (Exception ex) {
            return "[]";
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> fromJsonList(String json) {
        if (isBlank(json)) return List.of();
        try {
            List<Object> raw = MAPPER.readValue(json, List.class);
            return raw.stream().filter(Objects::nonNull).map(o -> o.toString().trim()).toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
