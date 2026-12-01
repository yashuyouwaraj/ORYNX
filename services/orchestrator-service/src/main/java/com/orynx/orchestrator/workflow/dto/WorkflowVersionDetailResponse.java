package com.orynx.orchestrator.workflow.dto;

import com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition;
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
public class WorkflowVersionDetailResponse {
    private Long id;
    private Long workflowId;
    private Integer versionNumber;
    private String name;
    private String goal;
    private Long createdAt;
    private Long createdByUserId;
    private boolean current;
    private WorkflowVersionDefinition definition;
}
