package com.orynx.orchestrator.form.dto;

import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormFieldDefinition {
    private String name;
    private String label;
    private String type;
    private boolean required;
    private List<String> options;
}
