package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.AgentDefinition;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.AgentRoleType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.DepartmentType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 5 data contracts for Advanced Agent Coordination & Dynamic AI Organizations.
 * Extends Phase 3/4 DTOs without introducing parallel registries, schedulers, or memory stores.
 */
public final class MissionCoordinationDtos {

    private MissionCoordinationDtos() {
    }

    public enum DelegationMessageType {
        DELEGATE,
        ACCEPT,
        REJECT,
        CONTEXT_HANDOFF,
        RESULT_HANDOFF,
        CLARIFY,
        STATUS,
        ESCALATE,
        CANCEL
    }

    public enum MemoryKnowledgeType {
        OBSERVATION,
        HYPOTHESIS,
        VALIDATED_FINDING,
        DECISION
    }

    public enum ConflictType {
        CONTRADICTORY_FINDINGS,
        REVIEW_REJECTION,
        COMPLETION_DISAGREEMENT,
        CAPABILITY_MISMATCH,
        AGENT_UNAVAILABLE,
        DELEGATION_DEADLINE_EXCEEDED
    }

    public enum ConflictSeverity {
        LOW,
        MEDIUM,
        HIGH,
        CRITICAL
    }

    public enum AdaptiveOrgChangeType {
        ADD_AGENT,
        REMOVE_UNASSIGNED_AGENT,
        REASSIGN_TASK,
        ADD_SPECIALIST_REVIEWER,
        UPDATE_DEPARTMENT
    }

    public record AgentSpecializationProfile(
            String agentKey,
            DepartmentType department,
            AgentRoleType role,
            List<String> specializedCapabilities,
            List<String> responsibilityBoundaries,
            List<String> expertiseTags,
            Map<String, Object> inputContract,
            Map<String, Object> outputContract,
            boolean canCollaborate,
            boolean canDelegate,
            boolean canReview,
            String maxRiskLevel,
            String preferredModel,
            Map<String, Object> executionConstraints
    ) {
    }

    public record AgentCandidate(
            AgentSpecializationProfile profile,
            int activeTaskCount,
            int maxConcurrentTasks,
            boolean available,
            boolean modelAvailable,
            Double recordedSuccessRate,
            Integer recordedCompletedTasks,
            Double estimatedCostUnits
    ) {
    }

    public record AllocationTaskRequest(
            String missionId,
            String taskKey,
            DepartmentType preferredDepartment,
            List<String> requiredCapabilities,
            String complexity,
            String riskLevel,
            boolean requiresReviewer,
            String authorAgentKey,
            List<AgentCandidate> candidates
    ) {
    }

    public record AgentScoreBreakdown(
            String agentKey,
            double totalScore,
            double capabilityScore,
            double roleScore,
            double workloadScore,
            double performanceScore,
            boolean performanceDataRecorded,
            boolean eligible,
            String rejectionReason
    ) {
    }

    public record AllocationDecision(
            String missionId,
            String taskKey,
            String selectedAgentKey,
            String selectionMode,
            String explanation,
            List<AgentScoreBreakdown> candidateScores,
            boolean deterministicFallbackUsed
    ) {
    }

    public record DelegationRequest(
            Long tenantId,
            String missionId,
            Long workflowId,
            Long executionId,
            String parentTaskKey,
            String delegatedTaskKey,
            String senderAgentKey,
            String recipientAgentKey,
            DelegationMessageType messageType,
            List<String> requiredCapabilities,
            Map<String, Object> inputContract,
            Map<String, Object> expectedOutputContract,
            Map<String, Object> payload,
            String correlationId,
            int delegationDepth,
            int maxDelegationDepth,
            long deadlineEpochMs,
            int attemptCount,
            int maxRetries
    ) {
    }

    public record DelegationRecord(
            boolean accepted,
            String idempotencyKey,
            String missionId,
            Long workflowId,
            Long executionId,
            String parentTaskKey,
            String delegatedTaskKey,
            String senderAgentKey,
            String recipientAgentKey,
            DelegationMessageType messageType,
            int delegationDepth,
            int maxDelegationDepth,
            long deadlineEpochMs,
            String correlationId,
            String reason,
            boolean persistedToAgentMessages,
            long timestamp
    ) {
    }

    public record CoordinatorAssessmentRequest(
            String missionId,
            MissionOrganizationPlan plan,
            Map<String, String> taskStatuses,
            Map<String, String> agentAvailability,
            Set<String> pendingApprovalTaskKeys,
            List<String> activeConflictIds
    ) {
    }

    public record CoordinatorRecommendation(
            String action,
            String targetTaskKey,
            String recommendedAgentKey,
            String rationale,
            boolean requiresGovernanceApproval
    ) {
    }

    public record CoordinatorAssessment(
            String missionId,
            String overallStatus,
            List<String> blockedTasks,
            List<String> failedTasks,
            List<String> completedTasks,
            Map<String, Integer> agentWorkload,
            List<CoordinatorRecommendation> recommendations,
            boolean planRevisionRecommended,
            boolean authorizesSensitiveOperations,
            long evaluatedAt
    ) {
    }

    public record PeerReviewRequest(
            String missionId,
            String taskKey,
            String authorAgentKey,
            String reviewerAgentKey,
            Map<String, Object> taskOutput,
            List<String> acceptanceCriteria,
            int attemptCount,
            int maxRetries,
            String fallbackAgentKey,
            boolean reviewerDisagreement
    ) {
    }

    public record PeerReviewResult(
            boolean approved,
            String decision,
            String taskKey,
            String authorAgentKey,
            String reviewerAgentKey,
            List<String> failedCriteria,
            boolean reworkRequested,
            boolean reassignRecommended,
            boolean escalateToHuman,
            String recommendedReassignAgentKey,
            String rationale
    ) {
    }

    public record SharedContextWriteRequest(
            String missionId,
            Long workflowId,
            DepartmentType department,
            String sourceAgentKey,
            MemoryKnowledgeType knowledgeType,
            String contextKey,
            Map<String, Object> content,
            List<String> evidenceRefs,
            boolean validatedByReviewer,
            Long ttlSeconds
    ) {
    }

    public record SharedContextWriteResponse(
            boolean stored,
            String scope,
            String scopeKey,
            String memoryKey,
            MemoryKnowledgeType knowledgeType,
            String reason
    ) {
    }

    public record ConflictReportRequest(
            String missionId,
            String taskKey,
            ConflictType conflictType,
            ConflictSeverity severity,
            List<String> involvedAgentKeys,
            Map<String, Object> evidenceA,
            Map<String, Object> evidenceB,
            boolean involvesGovernanceOrAuth,
            String summary,
            String correlationId
    ) {
    }

    public record ConflictResolutionDecision(
            String conflictId,
            String missionId,
            String taskKey,
            ConflictType conflictType,
            ConflictSeverity severity,
            String resolutionRoute,
            boolean requiresHumanEscalation,
            boolean resolvedByLlm,
            String rationale,
            List<String> evidenceKeysCompared,
            long timestamp
    ) {
    }

    public record AdaptiveOrgChangeRequest(
            AdaptiveOrgChangeType changeType,
            AgentDefinition agentToAdd,
            String agentKeyToRemove,
            String taskKey,
            String newAssignedAgentKey,
            DepartmentType newDepartment,
            Set<String> completedTaskKeys,
            Set<String> runningTaskKeys,
            String reason,
            String correlationId
    ) {
    }

    public record AdaptiveOrgChangeResult(
            boolean applied,
            AdaptiveOrgChangeType changeType,
            int newPlanVersion,
            boolean requiresReapproval,
            String reason
    ) {
    }
}
