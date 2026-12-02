package com.orynx.orchestrator.hitl.dto;

import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.hitl.ResumeDispatchStatus;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class HumanWaitResponse {

    private Long id;
    private Long userId;
    private Long workflowId;
    private Long executionId;
    private String taskKey;
    private HumanWaitType waitType;
    private String prompt;
    private String expectedSignalName;
    private HumanWaitStatus status;
    private String decisionPayloadJson;
    private String decisionComment;
    private Long respondedByUserId;
    private String respondedByEmail;
    private Long respondedAt;
    private Long expiresAt;
    private ResumeDispatchStatus resumeDispatchStatus;
    private String resumeFailureReason;
    private Long createdAt;
    private Long updatedAt;

    public static HumanWaitResponse fromEntity(HumanWait entity) {
        return HumanWaitResponse.builder()
                .id(entity.getId())
                .userId(entity.getUserId())
                .workflowId(entity.getWorkflowId())
                .executionId(entity.getExecutionId())
                .taskKey(entity.getTaskKey())
                .waitType(entity.getWaitType())
                .prompt(entity.getPrompt())
                .expectedSignalName(entity.getExpectedSignalName())
                .status(entity.getStatus())
                .decisionPayloadJson(entity.getDecisionPayloadJson())
                .decisionComment(entity.getDecisionComment())
                .respondedByUserId(entity.getRespondedByUserId())
                .respondedByEmail(entity.getRespondedByEmail())
                .respondedAt(entity.getRespondedAt())
                .expiresAt(entity.getExpiresAt())
                .resumeDispatchStatus(entity.getResumeDispatchStatus())
                .resumeFailureReason(entity.getResumeFailureReason())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
