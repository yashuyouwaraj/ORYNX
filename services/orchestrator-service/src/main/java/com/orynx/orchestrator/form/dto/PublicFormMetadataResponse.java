package com.orynx.orchestrator.form.dto;

import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PublicFormMetadataResponse {
    private String formKey;
    private String name;
    private String description;
    private List<FormFieldDefinition> fields;
}
