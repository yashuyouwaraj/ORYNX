package com.orynx.orchestrator.ai.dto;

import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AiWorkflowResponse {
    private String workflowName;
    private List<String> tasks;

    // Optional Phase 3 structured mission planning fields (backward-compatible)
    private String objective;
    private String expectedOutcome;
    private List<String> successCriteria;
    private String complexity;
    private String riskLevel;
    private List<String> departments;
    private List<String> requiredConnectors;
    private List<StructuredTask> structuredTasks;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class StructuredTask {
        private String taskKey;
        private String name;
        private String department;
        private String role;
        private List<String> dependsOn;
        private List<String> capabilities;
        private List<String> acceptanceCriteria;
        private Map<String, Object> inputContract;
        private Map<String, Object> outputContract;
        private Boolean requiresApproval;
        private String approvalCategory;
        private Integer maxRetries;
        private Long timeoutMs;
    }
}
