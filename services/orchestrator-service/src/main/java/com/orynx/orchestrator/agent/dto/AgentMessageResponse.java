package com.orynx.orchestrator.agent.dto;

import com.orynx.orchestrator.agent.AgentMessage;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AgentMessageResponse {
    private Long id;
    private Long workflowId;
    private Long executionId;
    private Long generation;
    private String fromAgentKey;
    private String toAgentKey;
    private String sourceTaskKey;
    private String targetTaskKey;
    private String messageType;
    private String payloadJson;
    private String correlationId;
    private String idempotencyKey;
    private Long createdAt;

    public static AgentMessageResponse fromEntity(AgentMessage entity) {
        return AgentMessageResponse.builder()
                .id(entity.getId())
                .workflowId(entity.getWorkflowId())
                .executionId(entity.getExecutionId())
                .generation(entity.getGeneration())
                .fromAgentKey(entity.getFromAgentKey())
                .toAgentKey(entity.getToAgentKey())
                .sourceTaskKey(entity.getSourceTaskKey())
                .targetTaskKey(entity.getTargetTaskKey())
                .messageType(entity.getMessageType())
                .payloadJson(entity.getPayloadJson())
                .correlationId(entity.getCorrelationId())
                .idempotencyKey(entity.getIdempotencyKey())
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
