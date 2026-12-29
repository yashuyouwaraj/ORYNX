package com.orynx.orchestrator.agent.org;

import java.util.List;
import java.util.Map;

/**
 * Data contracts for Phase 2 Dynamic Multi-Agent Organization Engine.
 * Reuses existing agents, agent_messages, organizational_memory_entries,
 * workflows, and human_waits without introducing a parallel execution engine.
 */
public final class MissionOrganizationDtos {

    private MissionOrganizationDtos() {
    }

    public enum DepartmentType {
        RESEARCH,
        STRATEGY,
        ENGINEERING,
        DATA_ANALYSIS,
        OPERATIONS,
        COMMUNICATIONS,
        QUALITY_ASSURANCE,
        SECURITY
    }

    public enum AgentRoleType {
        RESEARCHER,
        PLANNER,
        ANALYST,
        ENGINEER,
        EXECUTOR,
        REVIEWER,
        SECURITY,
        COORDINATOR
    }

    public enum ApprovalCategory {
        EXTERNAL_COMMUNICATION,
        GITHUB_MUTATION,
        MICROSOFT_FILE_MUTATION,
        FINANCIAL_OPERATION,
        PRODUCTION_DEPLOYMENT,
        DESTRUCTIVE_OPERATION
    }

    public record PlanMissionRequest(
            String missionId,
            String goal,
            List<String> requiredConnectors,
            Boolean includeSecurityReview,
            Integer maxRetries,
            Boolean useAiPlanner
    ) {
        public PlanMissionRequest(
                String missionId,
                String goal,
                List<String> requiredConnectors,
                Boolean includeSecurityReview,
                Integer maxRetries
        ) {
            this(missionId, goal, requiredConnectors, includeSecurityReview, maxRetries, false);
        }
    }

    public record AgentDefinition(
            String agentKey,
            AgentRoleType role,
            DepartmentType department,
            String displayName,
            String objective,
            List<String> responsibilities,
            List<String> capabilityRequirements,
            List<String> availableTools,
            Map<String, Object> inputContract,
            Map<String, Object> outputContract,
            Map<String, Object> executionConstraints,
            Map<String, Object> modelConfig,
            String memoryScopeRef,
            String status
    ) {
    }

    public record MissionTaskNode(
            String taskKey,
            String name,
            DepartmentType department,
            String assignedAgentKey,
            List<String> dependsOn,
            int wave,
            boolean requiresApproval,
            ApprovalCategory approvalCategory,
            List<String> acceptanceCriteria,
            int maxRetries,
            boolean escalateOnFailure,
            String fallbackAgentKey
    ) {
    }

    public record CommunicationEdge(
            String fromAgentKey,
            String toAgentKey,
            String sourceTaskKey,
            String targetTaskKey,
            String messageType,
            int maxHops
    ) {
    }

    public record MissionOrganizationPlan(
            String missionId,
            String goal,
            String complexity,
            List<DepartmentType> departments,
            List<AgentDefinition> agents,
            List<MissionTaskNode> tasks,
            List<CommunicationEdge> communicationEdges,
            List<String> approvalCheckpoints,
            List<String> completionCriteria,
            int parallelWaves,
            int maxCommunicationHops,
            Map<String, Object> observability
    ) {
    }

    public record ProvisionMissionOrgRequest(
            MissionOrganizationPlan plan,
            Long workflowId,
            String orgKey
    ) {
        public ProvisionMissionOrgRequest(MissionOrganizationPlan plan, Long workflowId) {
            this(plan, workflowId, null);
        }
    }

    public record ProvisionMissionOrgResponse(
            String missionId,
            List<String> createdAgentKeys,
            List<String> reusedAgentKeys,
            String memoryScopeKey,
            int taskCount,
            int approvalCheckpointCount
    ) {
    }

    public record ValidateAgentOutputRequest(
            String missionId,
            String taskKey,
            String agentKey,
            boolean selfClaimedSuccess,
            Map<String, Object> output,
            List<String> acceptanceCriteria,
            int attemptCount,
            int maxRetries,
            String fallbackAgentKey
    ) {
    }

    public record ValidateAgentOutputResponse(
            boolean approved,
            String decision,
            List<String> failedCriteria,
            boolean shouldRetry,
            boolean escalateToHuman,
            String recommendedReassignAgentKey,
            String reason
    ) {
    }

    public record CommunicationGuardResult(
            boolean allowed,
            String reason,
            int hopCount,
            int maxHops
    ) {
    }

    public record MaterializeMissionResponse(
            String missionId,
            Long workflowId,
            String workflowName,
            List<String> createdAgentKeys,
            List<String> reusedAgentKeys,
            String memoryScopeKey,
            int taskCount,
            int approvalCheckpointCount,
            String plannerSource,
            Long orgRefId
    ) {
        public MaterializeMissionResponse(
                String missionId,
                Long workflowId,
                String workflowName,
                List<String> createdAgentKeys,
                List<String> reusedAgentKeys,
                String memoryScopeKey,
                int taskCount,
                int approvalCheckpointCount,
                String plannerSource
        ) {
            this(missionId, workflowId, workflowName, createdAgentKeys, reusedAgentKeys,
                    memoryScopeKey, taskCount, approvalCheckpointCount, plannerSource, null);
        }
    }

    public record MissionCompletionResult(
            boolean complete,
            String status,
            List<String> incompleteTasks,
            List<String> pendingApprovals,
            List<String> failedTasks
    ) {
    }
}
