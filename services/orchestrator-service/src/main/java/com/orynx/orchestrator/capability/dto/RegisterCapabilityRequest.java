package com.orynx.orchestrator.capability.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RegisterCapabilityRequest {

    @NotBlank(message = "capabilityKey is required")
    @Size(min = 3, max = 64, message = "capabilityKey must be between 3 and 64 characters")
    private String capabilityKey;

    @NotBlank(message = "version is required")
    @Size(min = 5, max = 32, message = "version must be between 5 and 32 characters")
    private String version;

    @NotBlank(message = "displayName is required")
    @Size(max = 120, message = "displayName must not exceed 120 characters")
    private String displayName;

    @Size(max = 1000, message = "description must not exceed 1000 characters")
    private String description;

    @NotBlank(message = "category is required")
    @Size(min = 2, max = 40, message = "category must be between 2 and 40 characters")
    private String category;

    @NotBlank(message = "executionType is required")
    @Size(min = 2, max = 40, message = "executionType must be between 2 and 40 characters")
    private String executionType;

    private String inputSchemaJson;

    private String outputSchemaJson;

    private String metadataJson;
}
