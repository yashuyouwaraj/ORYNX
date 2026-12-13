package com.orynx.orchestrator.form;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dispatches claimed form submissions through the orchestrator's idempotent workflow
 * execution path and handles retry/terminal transitions and crash-recovery polling.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FormSubmissionDispatcher {

    public record DispatchOutcome(
            FormSubmissionStatus status,
            Long executionId,
            RuntimeException terminalException
    ) {}

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final FormTriggerRepository triggerRepository;
    private final FormSubmissionStore submissionStore;
    private final WorkflowService workflowService;

    @Value("${orynx.forms.batch-size:20}")
    private int batchSize = 20;

    @Getter
    @Value("${orynx.forms.lease-seconds:30}")
    private long leaseSeconds = 30L;

    @Getter
    @Value("${orynx.forms.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${orynx.forms.base-backoff-ms:2000}")
    private long baseBackoffMs = 2_000L;

    @Value("${orynx.forms.max-backoff-ms:60000}")
    private long maxBackoffMs = 60_000L;

    private final String defaultWorkerId = "form-worker-" + UUID.randomUUID().toString().substring(0, 8);

    public int pollAndDispatchOnce() {
        return pollAndDispatchOnce(defaultWorkerId);
    }

    public int pollAndDispatchOnce(String workerId) {
        List<FormSubmissionStore.FormSubmissionRecord> claimed =
                submissionStore.claimBatch(workerId, batchSize, leaseSeconds);
        int dispatchedCount = 0;
        for (FormSubmissionStore.FormSubmissionRecord rec : claimed) {
            DispatchOutcome outcome = dispatchClaimedSubmission(
                    rec.id(),
                    rec.formTriggerId(),
                    rec.submissionKey(),
                    rec.payloadJson(),
                    rec.attemptCount(),
                    rec.maxAttempts(),
                    workerId
            );
            if (outcome.status() == FormSubmissionStatus.DISPATCHED) {
                dispatchedCount++;
            }
        }
        return dispatchedCount;
    }

    public DispatchOutcome dispatchClaimedSubmission(
            long submissionId,
            Long formTriggerId,
            String submissionKey,
            String payloadJson,
            int currentAttemptCount,
            int effectiveMaxAttempts,
            String workerId
    ) {
        try {
            FormTrigger trigger = triggerRepository.findById(formTriggerId).orElse(null);
            if (trigger == null) {
                FormTriggerNotFoundException notFound =
                        new FormTriggerNotFoundException("Form trigger not found: " + formTriggerId);
                submissionStore.markFailed(submissionId, workerId, currentAttemptCount + 1, notFound.getMessage());
                return new DispatchOutcome(FormSubmissionStatus.FAILED, null, notFound);
            }
            if (!trigger.isEnabled()) {
                FormTriggerConflictException disabled =
                        new FormTriggerConflictException("Form trigger '" + trigger.getFormKey() + "' is disabled");
                submissionStore.markFailed(submissionId, workerId, currentAttemptCount + 1, disabled.getMessage());
                return new DispatchOutcome(FormSubmissionStatus.FAILED, null, disabled);
            }

            Map<String, Object> validatedFields = parseStoredPayload(payloadJson);
            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
            Map<String, Object> triggerMeta = new LinkedHashMap<>();
            triggerMeta.put("source", "FORM_SUBMISSION");
            triggerMeta.put("formKey", trigger.getFormKey());
            triggerMeta.put("triggerId", trigger.getId());
            triggerMeta.put("externalId", submissionKey);
            startReq.setInput(Map.of(
                    "_trigger", triggerMeta,
                    "form", validatedFields
            ));

            String executionIdempotencyKey = "form:" + trigger.getId() + ":" + submissionKey;
            WorkflowExecutionResponse execution = workflowService.startTriggeredExecution(
                    trigger.getWorkflowId(),
                    startReq,
                    trigger.getUserId(),
                    false,
                    executionIdempotencyKey,
                    "FORM_SUBMISSION"
            );

            submissionStore.markDispatched(submissionId, workerId, execution.getId());
            log.info("Form submission dispatched: formKey={}, executionId={}", trigger.getFormKey(), execution.getId());
            return new DispatchOutcome(FormSubmissionStatus.DISPATCHED, execution.getId(), null);
        } catch (WorkflowNotFoundException | IllegalArgumentException | FormValidationException ex) {
            int nextAttempt = currentAttemptCount + 1;
            submissionStore.markFailed(submissionId, workerId, nextAttempt, ex.getMessage());
            log.warn("Permanent form submission dispatch failure: submissionId={}, reason={}",
                    submissionId, ex.getMessage());
            return new DispatchOutcome(FormSubmissionStatus.FAILED, null, ex);
        } catch (RuntimeException ex) {
            int nextAttempt = currentAttemptCount + 1;
            if (nextAttempt >= effectiveMaxAttempts) {
                submissionStore.markFailed(submissionId, workerId, nextAttempt, ex.getMessage());
                log.error("Form submission dispatch exhausted retries: submissionId={}, attempts={}, reason={}",
                        submissionId, nextAttempt, ex.getMessage());
                return new DispatchOutcome(FormSubmissionStatus.FAILED, null, ex);
            }
            long delayMs = computeBackoffMs(nextAttempt);
            Instant nextAttemptAt = Instant.now().plusMillis(delayMs);
            submissionStore.markRetryWait(submissionId, workerId, nextAttempt, nextAttemptAt, ex.getMessage());
            log.warn("Transient form submission dispatch failure (retry scheduled): submissionId={}, attempt={}, delayMs={}",
                    submissionId, nextAttempt, delayMs);
            return new DispatchOutcome(FormSubmissionStatus.RETRY_WAIT, null, null);
        }
    }

    private Map<String, Object> parseStoredPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(payloadJson, new TypeReference<Map<String, Object>>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception ex) {
            throw new FormValidationException("Stored form payload is invalid JSON");
        }
    }

    long computeBackoffMs(int failedAttempt) {
        int exponent = Math.max(0, Math.min(failedAttempt - 1, 10));
        long scaled = baseBackoffMs * (1L << exponent);
        if (scaled < 0L || scaled > maxBackoffMs) {
            return maxBackoffMs;
        }
        return scaled;
    }
}
