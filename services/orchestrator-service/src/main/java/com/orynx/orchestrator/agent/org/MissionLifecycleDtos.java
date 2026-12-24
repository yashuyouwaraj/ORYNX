package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;

import java.util.List;
import java.util.Set;

/**
 * Data contracts for Phase 4 Mission Governance, Versioning & Lifecycle Control.
 * Reuses existing WorkflowVersion, HumanWait, and WorkflowEventRecorder semantics.
 */
public final class MissionLifecycleDtos {

    private MissionLifecycleDtos() {
    }

    public enum MissionLifecycleState {
        DRAFT,
        PLANNED,
        AWAITING_APPROVAL,
        APPROVED,
        PROVISIONING,
        READY,
        RUNNING,
        PAUSED,
        BLOCKED,
        COMPLETED,
        FAILED,
        CANCELLED,
        EXPIRED;

        public boolean isTerminal() {
            return this == COMPLETED || this == CANCELLED || this == EXPIRED;
        }
    }

    public record PlanVersionSnapshot(
            int version,
            String missionId,
            Long workflowId,
            MissionOrganizationPlan plan,
            String planHash,
            String reason,
            Long createdByUserId,
            long createdAt,
            boolean approved,
            Long approvedByUserId,
            Long approvedAt,
            boolean rolledBack,
            Integer sourceVersion
    ) {
    }

    public record PlanDiffResult(
            int fromVersion,
            int toVersion,
            List<String> addedTasks,
            List<String> removedTasks,
            List<String> modifiedTasks,
            List<String> changedDependencies,
            List<String> changedAgents,
            List<String> changedCapabilities,
            List<String> changedApprovals,
            List<String> changedAcceptanceCriteria,
            boolean requiresReapproval,
            boolean affectsCompletedOrRunning,
            List<String> invalidatedApprovalTaskKeys
    ) {
    }

    public record MissionApprovalRecord(
            String approvalId,
            Long tenantId,
            String missionId,
            Long workflowId,
            int planVersion,
            String taskKey,
            String operation,
            String actionHash,
            Long approvedByUserId,
            long approvedAt,
            long expiresAt,
            boolean revoked
    ) {
    }

    public record MissionAuditEntry(
            String eventId,
            Long tenantId,
            String missionId,
            Long workflowId,
            int planVersion,
            String actor,
            String eventType,
            String fromState,
            String toState,
            String reason,
            long timestamp,
            String correlationId
    ) {
    }

    public record MissionStateResponse(
            String missionId,
            Long workflowId,
            Long ownerUserId,
            MissionLifecycleState state,
            int currentPlanVersion,
            Integer executingPlanVersion,
            long generation,
            Set<MissionLifecycleState> allowedTransitions,
            String lastReason,
            long updatedAt
    ) {
    }

    public record TransitionRequest(
            String reason,
            String correlationId
    ) {
    }

    public record RevisePlanRequest(
            MissionOrganizationPlan newPlan,
            String reason,
            Set<String> completedTaskKeys,
            Set<String> runningTaskKeys,
            String correlationId
    ) {
    }

    public record ApprovePlanRequest(
            int planVersion,
            String expectedPlanHash,
            Long ttlSeconds,
            String reason,
            String correlationId
    ) {
    }

    public record RollbackPlanRequest(
            int targetVersion,
            String reason,
            String correlationId
    ) {
    }

    public record RecoveryResult(
            boolean accepted,
            String missionId,
            long generation,
            MissionLifecycleState state,
            List<String> preservedCompletedTasks,
            List<String> eligibleRecoveryTasks,
            String reason
    ) {
    }
}
