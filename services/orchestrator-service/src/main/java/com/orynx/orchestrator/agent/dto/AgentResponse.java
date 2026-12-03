package com.orynx.orchestrator.agent.dto;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentStatus;
import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AgentResponse {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Long id;
    private String agentKey;
    private String displayName;
    private String role;
    private AgentStatus status;
    private List<String> allowedCapabilities;
    private Map<String, Object> metadata;
    private Long createdAt;
    private Long updatedAt;

    public static AgentResponse fromEntity(Agent entity) {
        List<String> caps = List.of();
        if (entity.getAllowedCapabilitiesJson() != null && !entity.getAllowedCapabilitiesJson().isBlank()) {
            try {
                caps = MAPPER.readValue(entity.getAllowedCapabilitiesJson(), new TypeReference<>() {});
            } catch (Exception ignored) {
                caps = List.of();
            }
        }
        Map<String, Object> meta = null;
        if (entity.getMetadataJson() != null && !entity.getMetadataJson().isBlank()) {
            try {
                meta = MAPPER.readValue(entity.getMetadataJson(), new TypeReference<>() {});
            } catch (Exception ignored) {
                meta = null;
            }
        }
        return AgentResponse.builder()
                .id(entity.getId())
                .agentKey(entity.getAgentKey())
                .displayName(entity.getDisplayName())
                .role(entity.getRole())
                .status(entity.getStatus())
                .allowedCapabilities(caps)
                .metadata(meta)
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
