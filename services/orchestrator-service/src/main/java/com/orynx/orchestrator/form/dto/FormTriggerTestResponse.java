package com.orynx.orchestrator.form.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FormTriggerTestResponse {
    private Long triggerId;
    private String formKey;
    private boolean triggerEnabled;
    private boolean valid;
    private Map<String, Object> normalizedValues;
    private Integer fieldCount;
    private List<TestIssue> issues;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TestIssue {
        /**
         * Field name if field-specific; null for non-field issues.
         */
        private String field;
        private String message;
    }
}
