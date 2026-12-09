package com.orynx.orchestrator.form.dto;

import com.orynx.orchestrator.form.FormTrigger;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormTriggerResponse {
    private Long id;
    private Long workflowId;
    private String formKey;
    private String name;
    private String description;
    private List<FormFieldDefinition> fields;
    private boolean enabled;
    private long createdAt;
    private long updatedAt;

    public static FormTriggerResponse fromEntity(FormTrigger entity, List<FormFieldDefinition> fields) {
        return FormTriggerResponse.builder()
                .id(entity.getId())
                .workflowId(entity.getWorkflowId())
                .formKey(entity.getFormKey())
                .name(entity.getName())
                .description(entity.getDescription())
                .fields(fields)
                .enabled(entity.isEnabled())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
