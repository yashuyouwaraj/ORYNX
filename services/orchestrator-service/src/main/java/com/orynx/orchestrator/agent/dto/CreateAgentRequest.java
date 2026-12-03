package com.orynx.orchestrator.agent.dto;

import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CreateAgentRequest {
    private String agentKey;
    private String displayName;
    private String role;
    private List<String> allowedCapabilities;
    private Map<String, Object> metadata;
}
