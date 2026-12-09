package com.orynx.orchestrator.form.dto;

import com.orynx.orchestrator.form.FormSubmission;
import com.orynx.orchestrator.form.FormSubmissionStatus;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormSubmissionResponse {
    private Long id;
    private Long formTriggerId;
    private String submissionKey;
    private FormSubmissionStatus status;
    private int attemptCount;
    private Long executionId;
    private String failureReason;
    private long submittedAt;

    public static FormSubmissionResponse fromEntity(FormSubmission entity) {
        return FormSubmissionResponse.builder()
                .id(entity.getId())
                .formTriggerId(entity.getFormTriggerId())
                .submissionKey(entity.getSubmissionKey())
                .status(entity.getStatus())
                .attemptCount(entity.getAttemptCount())
                .executionId(entity.getExecutionId())
                .failureReason(entity.getFailureReason())
                .submittedAt(entity.getSubmittedAt())
                .build();
    }
}
