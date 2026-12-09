package com.orynx.orchestrator.form.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
public class CreateFormTriggerRequest {
    @NotNull
    private Long workflowId;

    @NotBlank
    private String formKey;

    @NotBlank
    private String name;

    private String description;

    @NotEmpty
    private List<FormFieldDefinition> fields;
}
