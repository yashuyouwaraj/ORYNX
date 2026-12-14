package com.orynx.orchestrator.form;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.form.dto.CreateFormTriggerRequest;
import com.orynx.orchestrator.form.dto.FormFieldDefinition;
import com.orynx.orchestrator.form.dto.FormSubmissionResponse;
import com.orynx.orchestrator.form.dto.FormSubmitResponse;
import com.orynx.orchestrator.form.dto.FormTriggerResponse;
import com.orynx.orchestrator.form.dto.FormTriggerTestResponse;
import com.orynx.orchestrator.form.dto.PublicFormMetadataResponse;
import com.orynx.orchestrator.form.dto.UpdateFormTriggerRequest;
import com.orynx.orchestrator.workflow.WorkflowService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
public class FormTriggerService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final FormTriggerRepository triggerRepository;
    private final FormSubmissionRepository submissionRepository;
    private final WorkflowService workflowService;
    private final FormSubmissionDispatcher submissionDispatcher;
    private final TransactionTemplate requiresNewTx;

    @Autowired
    public FormTriggerService(
            FormTriggerRepository triggerRepository,
            FormSubmissionRepository submissionRepository,
            WorkflowService workflowService,
            FormSubmissionDispatcher submissionDispatcher,
            PlatformTransactionManager transactionManager
    ) {
        this.triggerRepository = triggerRepository;
        this.submissionRepository = submissionRepository;
        this.workflowService = workflowService;
        this.submissionDispatcher = submissionDispatcher;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public FormTriggerResponse registerTrigger(CreateFormTriggerRequest request) {
        Long userId = requireCurrentUserId();
        workflowService.getWorkflow(request.getWorkflowId(), userId);

        String formKey = FormSchemaValidator.normalizeAndValidateFormKey(request.getFormKey());
        String name = request.getName() != null ? request.getName().trim() : "";
        if (name.isEmpty() || name.length() > 120) {
            throw new FormValidationException("name must be 1-120 characters");
        }
        String description = request.getDescription() != null ? request.getDescription().trim() : null;
        if (description != null && description.isEmpty()) {
            description = null;
        }
        if (description != null && description.length() > 500) {
            throw new FormValidationException("description must not exceed 500 characters");
        }

        String fieldsJson = FormSchemaValidator.validateAndSerializeFields(request.getFields());
        List<FormFieldDefinition> normalizedFields = FormSchemaValidator.deserializeFields(fieldsJson);

        if (triggerRepository.existsByFormKey(formKey)) {
            throw new FormTriggerConflictException("Form trigger key '" + formKey + "' is already registered");
        }

        long now = System.currentTimeMillis();
        FormTrigger entity = FormTrigger.builder()
                .userId(userId)
                .workflowId(request.getWorkflowId())
                .formKey(formKey)
                .name(name)
                .description(description)
                .fieldsJson(fieldsJson)
                .enabled(true)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            FormTrigger saved = triggerRepository.saveAndFlush(entity);
            return FormTriggerResponse.fromEntity(saved, normalizedFields);
        } catch (DataIntegrityViolationException ex) {
            throw new FormTriggerConflictException("Form trigger key '" + formKey + "' is already registered");
        }
    }

    @Transactional(readOnly = true)
    public Page<FormTriggerResponse> listTriggers(Pageable pageable) {
        Long userId = requireCurrentUserId();
        Pageable bounded = boundPageable(pageable);
        return triggerRepository.findByUserId(userId, bounded)
                .map(t -> FormTriggerResponse.fromEntity(t, FormSchemaValidator.deserializeFields(t.getFieldsJson())));
    }

    @Transactional(readOnly = true)
    public Page<FormTriggerResponse> listTriggersForWorkflow(Long workflowId, Pageable pageable) {
        Long userId = requireCurrentUserId();
        Pageable bounded = boundPageable(pageable);
        return triggerRepository.findByWorkflowIdAndUserId(workflowId, userId, bounded)
                .map(t -> FormTriggerResponse.fromEntity(t, FormSchemaValidator.deserializeFields(t.getFieldsJson())));
    }

    @Transactional(readOnly = true)
    public FormTriggerResponse getTrigger(Long triggerId) {
        Long userId = requireCurrentUserId();
        FormTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));
        return FormTriggerResponse.fromEntity(entity, FormSchemaValidator.deserializeFields(entity.getFieldsJson()));
    }

    @Transactional
    public FormTriggerResponse setEnabled(Long triggerId, boolean enabled) {
        Long userId = requireCurrentUserId();
        FormTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));
        entity.setEnabled(enabled);
        entity.setUpdatedAt(System.currentTimeMillis());
        FormTrigger saved = triggerRepository.save(entity);
        return FormTriggerResponse.fromEntity(saved, FormSchemaValidator.deserializeFields(saved.getFieldsJson()));
    }

    @Transactional
    public void deleteTrigger(Long triggerId) {
        Long userId = requireCurrentUserId();
        FormTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));
        triggerRepository.delete(entity);
    }

    @Transactional
    public FormTriggerResponse updateTrigger(Long triggerId, UpdateFormTriggerRequest request) {
        Long userId = requireCurrentUserId();
        FormTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));

        // Reject immutable fields if present
        if (request.getFormKey() != null) {
            throw new FormValidationException("formKey is immutable and cannot be updated");
        }
        if (request.getWorkflowId() != null) {
            throw new FormValidationException("workflowId is immutable and cannot be updated");
        }

        // Reject empty body (all null)
        if (request.getName() == null && request.getDescription() == null && request.getFields() == null) {
            throw new FormValidationException("At least one of name, description, or fields must be provided");
        }

        // Apply name if present
        if (request.getName() != null) {
            String name = request.getName().trim();
            if (name.isEmpty() || name.length() > 120) {
                throw new FormValidationException("name must be 1-120 characters");
            }
            entity.setName(name);
        }

        // Apply description if present
        if (request.getDescription() != null) {
            String description = request.getDescription().trim();
            if (description.isEmpty()) {
                description = null;
            }
            if (description != null && description.length() > 500) {
                throw new FormValidationException("description must not exceed 500 characters");
            }
            entity.setDescription(description);
        }

        // Apply fields if present
        if (request.getFields() != null) {
            String fieldsJson = FormSchemaValidator.validateAndSerializeFields(request.getFields());
            entity.setFieldsJson(fieldsJson);
        }

        entity.setUpdatedAt(System.currentTimeMillis());
        FormTrigger saved = triggerRepository.save(entity);
        return FormTriggerResponse.fromEntity(saved, FormSchemaValidator.deserializeFields(saved.getFieldsJson()));
    }

    @Transactional(readOnly = true)
    public FormTriggerTestResponse testTrigger(Long triggerId, byte[] rawBody) {
        Long userId = requireCurrentUserId();
        FormTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));

        if (rawBody != null && rawBody.length > FormSchemaValidator.MAX_PAYLOAD_BYTES) {
            throw new FormValidationException("Form submission payload exceeds maximum size of " + FormSchemaValidator.MAX_PAYLOAD_BYTES + " bytes");
        }

        List<FormTriggerTestResponse.TestIssue> issues = new java.util.ArrayList<>();
        List<FormFieldDefinition> fields;
        try {
            fields = FormSchemaValidator.deserializeFields(entity.getFieldsJson());
        } catch (FormValidationException ex) {
            issues.add(FormTriggerTestResponse.TestIssue.builder()
                    .field(null)
                    .message("Invalid stored form field schema")
                    .build());
            return FormTriggerTestResponse.builder()
                    .triggerId(entity.getId())
                    .formKey(entity.getFormKey())
                    .triggerEnabled(entity.isEnabled())
                    .valid(false)
                    .normalizedValues(null)
                    .fieldCount(0)
                    .issues(issues)
                    .build();
        }

        try {
            Map<String, Object> normalized = FormSchemaValidator.parseAndValidateSubmissionPayload(rawBody, fields);
            return FormTriggerTestResponse.builder()
                    .triggerId(entity.getId())
                    .formKey(entity.getFormKey())
                    .triggerEnabled(entity.isEnabled())
                    .valid(true)
                    .normalizedValues(normalized)
                    .fieldCount(fields.size())
                    .issues(List.of())
                    .build();
        } catch (FormValidationException ex) {
            issues.add(FormTriggerTestResponse.TestIssue.builder()
                    .field(ex.getField())
                    .message(ex.getMessage())
                    .build());
            return FormTriggerTestResponse.builder()
                    .triggerId(entity.getId())
                    .formKey(entity.getFormKey())
                    .triggerEnabled(entity.isEnabled())
                    .valid(false)
                    .normalizedValues(null)
                    .fieldCount(fields.size())
                    .issues(issues)
                    .build();
        }
    }

    @Transactional(readOnly = true)
    public Page<FormSubmissionResponse> listSubmissions(Long triggerId, Pageable pageable) {
        Long userId = requireCurrentUserId();
        triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + triggerId));
        Pageable bounded = boundPageable(pageable);
        return submissionRepository.findByFormTriggerIdOrderBySubmittedAtDescIdDesc(triggerId, bounded)
                .map(FormSubmissionResponse::fromEntity);
    }

    @Transactional(readOnly = true)
    public PublicFormMetadataResponse getPublicForm(String rawFormKey) {
        String formKey = FormSchemaValidator.normalizeAndValidateFormKey(rawFormKey);
        FormTrigger trigger = triggerRepository.findByFormKey(formKey)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + formKey));
        if (!trigger.isEnabled()) {
            throw new FormTriggerConflictException("Form trigger '" + formKey + "' is disabled");
        }
        return PublicFormMetadataResponse.builder()
                .formKey(trigger.getFormKey())
                .name(trigger.getName())
                .description(trigger.getDescription())
                .fields(FormSchemaValidator.deserializeFields(trigger.getFieldsJson()))
                .build();
    }

    public FormSubmitResponse submitForm(String rawFormKey, String idempotencyKeyHeader, byte[] rawBody) {
        if (rawBody != null && rawBody.length > FormSchemaValidator.MAX_PAYLOAD_BYTES) {
            throw new FormValidationException(
                    "Form submission payload exceeds maximum size of " + FormSchemaValidator.MAX_PAYLOAD_BYTES + " bytes"
            );
        }

        String formKey = FormSchemaValidator.normalizeAndValidateFormKey(rawFormKey);
        FormTrigger trigger = triggerRepository.findByFormKey(formKey)
                .orElseThrow(() -> new FormTriggerNotFoundException("Form trigger not found: " + formKey));
        if (!trigger.isEnabled()) {
            throw new FormTriggerConflictException("Form trigger '" + formKey + "' is disabled");
        }

        String submissionKey = FormSchemaValidator.validateSubmissionKey(idempotencyKeyHeader);
        List<FormFieldDefinition> fields = FormSchemaValidator.deserializeFields(trigger.getFieldsJson());
        Map<String, Object> validatedFields = FormSchemaValidator.parseAndValidateSubmissionPayload(rawBody, fields);
        String payloadJson = serializePayload(validatedFields);

        String requestWorkerId = "http-form-" + UUID.randomUUID().toString().substring(0, 8);
        int maxAttempts = Math.max(1, submissionDispatcher.getMaxAttempts());
        long leaseSeconds = Math.max(1L, submissionDispatcher.getLeaseSeconds());

        FormSubmission claimed;
        try {
            claimed = requiresNewTx.execute(status -> {
                Instant now = Instant.now();
                FormSubmission s = FormSubmission.builder()
                        .formTriggerId(trigger.getId())
                        .submissionKey(submissionKey)
                        .payloadJson(payloadJson)
                        .status(FormSubmissionStatus.CLAIMED)
                        .attemptCount(0)
                        .maxAttempts(maxAttempts)
                        .nextAttemptAt(now)
                        .lockedBy(requestWorkerId)
                        .lockedUntil(now.plusSeconds(leaseSeconds))
                        .submittedAt(now.toEpochMilli())
                        .updatedAt(now)
                        .build();
                return submissionRepository.saveAndFlush(s);
            });
        } catch (DataIntegrityViolationException ex) {
            Optional<FormSubmission> existing =
                    submissionRepository.findByFormTriggerIdAndSubmissionKey(trigger.getId(), submissionKey);
            if (existing.isPresent() && existing.get().getStatus() == FormSubmissionStatus.FAILED) {
                throw new FormTriggerConflictException(
                        "Form submission '" + submissionKey + "' previously failed dispatch; retry with a new Idempotency-Key"
                );
            }
            return FormSubmitResponse.builder()
                    .formKey(formKey)
                    .submissionKey(submissionKey)
                    .status(FormSubmissionStatus.DUPLICATE)
                    .executionId(existing.map(FormSubmission::getExecutionId).orElse(null))
                    .duplicate(true)
                    .build();
        }

        if (claimed == null || claimed.getId() == null) {
            throw new IllegalStateException("Failed to claim durable form submission");
        }

        FormSubmissionDispatcher.DispatchOutcome outcome = submissionDispatcher.dispatchClaimedSubmission(
                claimed.getId(),
                trigger.getId(),
                submissionKey,
                payloadJson,
                0,
                maxAttempts,
                requestWorkerId
        );

        if (outcome.status() == FormSubmissionStatus.FAILED) {
            throw outcome.terminalException() != null
                    ? outcome.terminalException()
                    : new IllegalStateException("Form submission dispatch failed");
        }

        return FormSubmitResponse.builder()
                .formKey(formKey)
                .submissionKey(submissionKey)
                .status(outcome.status())
                .executionId(outcome.executionId())
                .duplicate(false)
                .build();
    }

    private static String serializePayload(Map<String, Object> validatedFields) {
        try {
            return JSON_MAPPER.writeValueAsString(validatedFields != null ? validatedFields : Map.of());
        } catch (Exception ex) {
            throw new FormValidationException("Unable to serialize validated form payload");
        }
    }

    private Long requireCurrentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private Pageable boundPageable(Pageable pageable) {
        int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
        int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
        Sort sort = (pageable != null && pageable.getSort().isSorted())
                ? pageable.getSort()
                : Sort.by(Sort.Order.desc("id"));
        return PageRequest.of(page, size, sort);
    }
}
