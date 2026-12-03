package com.orynx.orchestrator.memory.dto;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.memory.MemoryScope;
import com.orynx.orchestrator.memory.OrganizationalMemoryEntry;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryEntryResponse {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Long id;
    private MemoryScope scope;
    private String scopeKey;
    private String memoryKey;
    private Object value;
    private List<String> tags;
    private String sourceAgentKey;
    private Long sourceExecutionId;
    private Long expiresAt;
    private Long version;
    private Long createdAt;
    private Long updatedAt;

    public static MemoryEntryResponse fromEntity(OrganizationalMemoryEntry entity) {
        return MemoryEntryResponse.builder()
                .id(entity.getId())
                .scope(entity.getScope())
                .scopeKey(entity.getScopeKey())
                .memoryKey(entity.getMemoryKey())
                .value(parseValue(entity.getValueJson()))
                .tags(parseTags(entity.getTagsJson()))
                .sourceAgentKey(entity.getSourceAgentKey())
                .sourceExecutionId(entity.getSourceExecutionId())
                .expiresAt(entity.getExpiresAt())
                .version(entity.getVersion())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private static Object parseValue(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, Object.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<String> parseTags(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }
}
