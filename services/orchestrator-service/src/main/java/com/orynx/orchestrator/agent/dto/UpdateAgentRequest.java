package com.orynx.orchestrator.agent.dto;

import com.orynx.orchestrator.agent.AgentStatus;
import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UpdateAgentRequest {
    private String displayName;
    private String role;
    private AgentStatus status;
    private List<String> allowedCapabilities;
    private Map<String, Object> metadata;
}
