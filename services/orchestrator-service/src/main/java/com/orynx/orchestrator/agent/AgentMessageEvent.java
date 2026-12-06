package com.orynx.orchestrator.agent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentMessageEvent {

    public static final String TOPIC = "agent-messages";
    public static final String EVENT_TYPE = "AgentMessageEvent";

    private String eventId;
    private Long userId;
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
    private Long timestamp;
}
