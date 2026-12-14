package com.orynx.orchestrator.form.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request to update an existing form trigger.
 * Only name, description, and fields are mutable.
 * formKey and workflowId are immutable and must not be provided.
 * Absent/null fields are left unchanged; description "" clears it.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = false)
public class UpdateFormTriggerRequest {

    @Size(min = 1, max = 120, message = "name must be 1-120 characters")
    private String name;

    @Size(max = 500, message = "description must not exceed 500 characters")
    private String description;

    private List<FormFieldDefinition> fields;

    // Immutable fields - must be rejected if present in request
    private String formKey;

    private Long workflowId;
}