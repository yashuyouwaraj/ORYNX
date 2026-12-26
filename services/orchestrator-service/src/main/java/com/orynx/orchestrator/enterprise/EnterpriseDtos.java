package com.orynx.orchestrator.enterprise;

import java.util.List;
import java.util.Set;

/**
 * Phase 8 Enterprise Platform & Ecosystem data contracts.
 * Reuses existing JWT user identity and tenant ownership without duplicating auth.
 */
public final class EnterpriseDtos {

    private EnterpriseDtos() {
    }

    public enum OrgStatus {
        ACTIVE,
        SUSPENDED
    }

    public enum MembershipStatus {
        ACTIVE,
        INVITED,
        REVOKED
    }

    public enum EnterpriseRole {
        PLATFORM_ADMIN,
        ORGANIZATION_OWNER,
        ORGANIZATION_ADMIN,
        WORKSPACE_ADMIN,
        SECURITY_ADMIN,
        BILLING_ADMIN,
        MISSION_MANAGER,
        AGENT_OPERATOR,
        APPROVER,
        AUDITOR,
        MEMBER,
        VIEWER
    }

    public enum EnterprisePermission {
        VIEW_ORG,
        MANAGE_ORG,
        MANAGE_WORKSPACES,
        MANAGE_MEMBERS,
        MANAGE_POLICIES,
        MANAGE_CONNECTORS,
        MANAGE_MISSIONS,
        OPERATE_AGENTS,
        APPROVE_ACTIONS,
        VIEW_USAGE,
        VIEW_AUDIT
    }

    public record CreateOrgRequest(
            String orgKey,
            String displayName,
            String correlationId
    ) {
    }

    public record OrgResponse(
            String orgKey,
            String displayName,
            Long ownerUserId,
            OrgStatus status,
            long updatedAt
    ) {
    }

    public record CreateWorkspaceRequest(
            String workspaceKey,
            String displayName,
            String correlationId
    ) {
    }

    public record WorkspaceResponse(
            String orgKey,
            String workspaceKey,
            String displayName,
            String status,
            long updatedAt
    ) {
    }

    public record AssignMemberRequest(
            Long targetUserId,
            EnterpriseRole role,
            MembershipStatus status,
            String correlationId
    ) {
    }

    public record MemberResponse(
            String orgKey,
            Long userId,
            EnterpriseRole role,
            MembershipStatus status,
            Set<EnterprisePermission> permissions,
            long updatedAt
    ) {
    }

    public record UpdatePolicyRequest(
            List<String> allowedProviders,
            List<String> allowedModels,
            Integer maxContextTokens,
            Long dailyTokenBudget,
            Boolean requireApprovalExternalComms,
            Boolean requireApprovalProdDeploy,
            String correlationId
    ) {
    }

    public record PolicyResponse(
            String orgKey,
            List<String> allowedProviders,
            List<String> allowedModels,
            int maxContextTokens,
            long dailyTokenBudget,
            boolean requireApprovalExternalComms,
            boolean requireApprovalProdDeploy,
            long updatedAt
    ) {
    }

    public record ModelPolicyCheckRequest(
            String provider,
            String modelId,
            int requestedContextTokens,
            long currentDailyTokensUsed
    ) {
    }

    public record ModelPolicyCheckResponse(
            boolean allowed,
            String decision,
            String reason
    ) {
    }

    public record RecordUsageRequest(
            String idempotencyKey,
            String workspaceKey,
            String sourceType,
            String provider,
            String modelId,
            Integer promptTokens,
            Integer completionTokens,
            Double estimatedCostUsd,
            boolean failed
    ) {
    }

    public record UsageSummaryResponse(
            String orgKey,
            long totalRecords,
            long failedRecords,
            long totalPromptTokens,
            long totalCompletionTokens,
            double estimatedCostUsd,
            boolean costIsEstimatedOnly
    ) {
    }

    public record EnterpriseAuditResponse(
            Long id,
            String orgKey,
            Long userId,
            String actorRole,
            String action,
            String resourceType,
            String resourceId,
            String outcome,
            String policyDecision,
            String correlationId,
            long createdAt
    ) {
    }
}
