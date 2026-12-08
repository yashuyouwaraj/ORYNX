package com.orynx.orchestrator.workflow.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CreateWorkflowTaskRequest {

    private String taskKey;

    @NotBlank
    private String name;

    private String taskType;

    private List<String> dependsOn;

    private Map<String, Object> config;

    private Map<String, Object> when;

    private String joinPolicy;

    private Long timeoutMs;

    private Integer maxRetries;

    private Map<String, Object> retryPolicy;

    private Integer executionOrder;

    private String priority;

    private String agentKey;
}
