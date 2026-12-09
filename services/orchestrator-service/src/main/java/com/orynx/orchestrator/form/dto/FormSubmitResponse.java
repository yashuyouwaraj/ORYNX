package com.orynx.orchestrator.form.dto;

import com.orynx.orchestrator.form.FormSubmissionStatus;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormSubmitResponse {
    private String formKey;
    private String submissionKey;
    private FormSubmissionStatus status;
    private Long executionId;
    private boolean duplicate;
}
