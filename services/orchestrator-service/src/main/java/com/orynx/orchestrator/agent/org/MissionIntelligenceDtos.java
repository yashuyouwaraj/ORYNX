package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanDiffResult;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.DepartmentType;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 6 data contracts for Autonomous Mission Intelligence & Adaptive Planning.
 * Central principle: AI Kernel reasons and proposes; governed runtime executes;
 * human approval controls sensitive actions.
 */
public final class MissionIntelligenceDtos {

    private MissionIntelligenceDtos() {
    }

    public enum RecommendationAction {
        CONTINUE,
        RETRY,
        REASSIGN,
        DELEGATE,
        REVISE_PLAN,
        REQUEST_APPROVAL,
        ESCALATE_HUMAN,
        COMPLETE
    }

    public enum LearningCategory {
        SUCCESS_PATTERN,
        FAILED_APPROACH,
        VALIDATED_FINDING,
        REVIEWER_FEEDBACK,
        CAPABILITY_OBSERVATION,
        MISSION_LESSON
    }

    public record MissionIntelligenceContext(
            String missionId,
            Long workflowId,
            String objective,
            String expectedOutcome,
            int planVersion,
            String planHash,
            MissionLifecycleState missionState,
            String executionState,
            List<DepartmentType> departments,
            List<String> agentKeys,
            List<String> completedTasks,
            List<String> runningTasks,
            List<String> blockedTasks,
            List<String> failedTasks,
            List<String> pendingApprovals,
            List<String> acceptanceCriteria,
            Map<String, Object> upstreamOutputs,
            List<String> validatedFindings,
            List<String> risksAndConstraints,
            List<String> availableConnectors,
            boolean secretsRedacted,
            int contextBytes
    ) {
    }

    public record IntelligenceRecommendation(
            String id,
            RecommendationAction action,
            String reason,
            List<String> evidenceRefs,
            List<String> affectedTaskKeys,
            List<String> affectedAgentKeys,
            String riskLevel,
            String expectedImpact,
            List<String> requiredPermissions,
            boolean requiresHumanIntervention,
            boolean requiresApproval
    ) {
    }

    public record MissionIntelligenceAssessRequest(
            Map<String, String> taskStatuses,
            Map<String, Integer> taskRetryCounts,
            Map<String, String> agentAvailability,
            Set<String> pendingApprovalTaskKeys,
            Map<String, Object> upstreamOutputs,
            List<String> validatedFindings,
            List<String> activeConflictIds,
            List<String> missingCapabilities,
            List<String> availableConnectors,
            Boolean deadlineAtRisk,
            String correlationId
    ) {
    }

    public record MissionIntelligenceAssessResponse(
            MissionIntelligenceContext context,
            String healthStatus,
            List<IntelligenceRecommendation> recommendations,
            boolean planRevisionRecommended,
            boolean authorizesSensitiveOperations,
            String stage,
            long evaluatedAt
    ) {
    }

    public record ProposeAdaptivePlanRequest(
            String reason,
            String changedObjective,
            MissionOrganizationPlan proposedPlan,
            Set<String> completedTaskKeys,
            Set<String> runningTaskKeys,
            Boolean useAiPlanner,
            String correlationId
    ) {
    }

    public record ProposedAdaptivePlanResponse(
            String proposalId,
            String missionId,
            int basePlanVersion,
            String basePlanHash,
            MissionOrganizationPlan proposedPlan,
            PlanDiffResult diff,
            boolean validationPassed,
            List<String> validationErrors,
            String plannerSource,
            boolean requiresApproval,
            String stage,
            long createdAt
    ) {
    }

    public record ApplyAdaptiveRevisionRequest(
            MissionOrganizationPlan proposedPlan,
            int expectedBaseVersion,
            String reason,
            Set<String> completedTaskKeys,
            Set<String> runningTaskKeys,
            String correlationId
    ) {
    }

    public record ApplyAdaptiveRevisionResponse(
            boolean applied,
            String missionId,
            int previousPlanVersion,
            int newPlanVersion,
            boolean requiresReapproval,
            MissionLifecycleState missionState,
            String stage,
            String reason
    ) {
    }

    public record RecordMissionLearningRequest(
            Long workflowId,
            DepartmentType department,
            String sourceAgentKey,
            LearningCategory category,
            String learningKey,
            Map<String, Object> content,
            List<String> evidenceRefs,
            boolean validatedByReviewer,
            Long ttlSeconds
    ) {
    }

    public record RecordMissionLearningResponse(
            boolean stored,
            String missionId,
            LearningCategory category,
            String memoryKey,
            String scope,
            String scopeKey,
            String reason
    ) {
    }
}
