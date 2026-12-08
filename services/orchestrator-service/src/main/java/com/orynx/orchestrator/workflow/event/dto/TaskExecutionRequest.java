package com.orynx.orchestrator.workflow.event.dto;

import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TaskExecutionRequest {

    private String taskKey;

    private String name;

    private String taskType;

    private List<String> dependsOn;

    private Map<String, Object> config;

    private Map<String, Object> when;

    private String joinPolicy;

    private Long timeoutMs;

    private Integer executionOrder;

    private Integer maxRetries;

    private Map<String, Object> retryPolicy;

    private String priority;

    private String agentKey;

}
