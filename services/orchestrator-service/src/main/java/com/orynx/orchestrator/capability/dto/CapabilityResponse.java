package com.orynx.orchestrator.capability.dto;

import com.orynx.orchestrator.capability.Capability;
import com.orynx.orchestrator.capability.CapabilityStatus;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class CapabilityResponse {

    private Long id;
    private String capabilityKey;
    private String version;
    private String displayName;
    private String description;
    private String category;
    private String executionType;
    private String inputSchemaJson;
    private String outputSchemaJson;
    private String metadataJson;
    private CapabilityStatus status;
    private String deprecatedReason;
    private Long deprecatedAt;
    private Long createdByUserId;
    private Long createdAt;
    private Long updatedAt;

    public static CapabilityResponse fromEntity(Capability entity) {
        return CapabilityResponse.builder()
                .id(entity.getId())
                .capabilityKey(entity.getCapabilityKey())
                .version(entity.getVersion())
                .displayName(entity.getDisplayName())
                .description(entity.getDescription())
                .category(entity.getCategory())
                .executionType(entity.getExecutionType())
                .inputSchemaJson(entity.getInputSchemaJson())
                .outputSchemaJson(entity.getOutputSchemaJson())
                .metadataJson(entity.getMetadataJson())
                .status(entity.getStatus())
                .deprecatedReason(entity.getDeprecatedReason())
                .deprecatedAt(entity.getDeprecatedAt())
                .createdByUserId(entity.getCreatedByUserId())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
