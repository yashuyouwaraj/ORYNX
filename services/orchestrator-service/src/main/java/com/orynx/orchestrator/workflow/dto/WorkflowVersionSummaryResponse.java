package com.orynx.orchestrator.workflow.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkflowVersionSummaryResponse {
    private Long id;
    private Long workflowId;
    private Integer versionNumber;
    private String name;
    private String goal;
    private int taskCount;
    private Long createdAt;
    private Long createdByUserId;
    private boolean current;
}
