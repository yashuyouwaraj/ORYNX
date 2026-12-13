package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.secrets.SecretCipher;
import com.orynx.orchestrator.webhook.dto.CreateWebhookTriggerRequest;
import com.orynx.orchestrator.webhook.dto.WebhookDeliveryResponse;
import com.orynx.orchestrator.webhook.dto.WebhookIngressResponse;
import com.orynx.orchestrator.webhook.dto.WebhookTriggerResponse;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.Map;
import java.util.Optional;

@Service
@Slf4j
public class WebhookService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final WebhookTriggerRepository triggerRepository;
    private final WebhookDeliveryRepository deliveryRepository;
    private final WebhookDeliveryDispatcher deliveryDispatcher;
    private final WorkflowService workflowService;
    private final SecretCipher secretCipher;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate requiresNewTx;

    private final int maxAttempts;

    @Autowired
    public WebhookService(
            WebhookTriggerRepository triggerRepository,
            WebhookDeliveryRepository deliveryRepository,
            WebhookDeliveryDispatcher deliveryDispatcher,
            WorkflowService workflowService,
            SecretCipher secretCipher,
            PlatformTransactionManager transactionManager,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.webhooks.max-attempts:5}") int maxAttempts
    ) {
        this.triggerRepository = triggerRepository;
        this.deliveryRepository = deliveryRepository;
        this.deliveryDispatcher = deliveryDispatcher;
        this.workflowService = workflowService;
        this.secretCipher = secretCipher;
        this.meterRegistry = meterRegistry;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.maxAttempts = maxAttempts;
    }

    @Transactional
    public WebhookTriggerResponse registerTrigger(CreateWebhookTriggerRequest request) {
        Long userId = requireCurrentUserId();
        workflowService.getWorkflow(request.getWorkflowId(), userId);

        String triggerKey = WebhookSecurityValidator.normalizeAndValidateTriggerKey(request.getTriggerKey());
        String eventType = WebhookSecurityValidator.normalizeAndValidateEventType(request.getEventType());
        String name = request.getName() != null ? request.getName().trim() : "";
        if (name.isEmpty()) {
            throw new WebhookValidationException("name must not be blank");
        }
        int replayWindow = request.getReplayWindowSeconds() != null ? request.getReplayWindowSeconds() : 300;
        if (replayWindow < 30 || replayWindow > 3600) {
            throw new WebhookValidationException("replayWindowSeconds must be between 30 and 3600");
        }

        if (triggerRepository.existsByTriggerKey(triggerKey)) {
            throw new WebhookTriggerConflictException("Webhook trigger key '" + triggerKey + "' is already registered");
        }

        String plainSecret = WebhookSecurityValidator.validateProvidedSecret(request.getSigningSecret());
        SecretCipher.EncryptedPayload encrypted = secretCipher.encrypt(plainSecret);

        long now = System.currentTimeMillis();
        WebhookTrigger entity = WebhookTrigger.builder()
                .userId(userId)
                .workflowId(request.getWorkflowId())
                .triggerKey(triggerKey)
                .name(name)
                .eventType(eventType)
                .enabled(true)
                .encryptedSecret(encrypted.ciphertextBase64())
                .secretIv(encrypted.ivBase64())
                .secretKeyVersion(encrypted.keyVersion())
                .replayWindowSeconds(replayWindow)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            WebhookTrigger saved = triggerRepository.saveAndFlush(entity);
            return WebhookTriggerResponse.fromEntity(saved, plainSecret);
        } catch (DataIntegrityViolationException ex) {
            throw new WebhookTriggerConflictException("Webhook trigger key '" + triggerKey + "' is already registered");
        }
    }

    @Transactional(readOnly = true)
    public Page<WebhookTriggerResponse> listTriggers(Pageable pageable) {
        Long userId = requireCurrentUserId();
        Pageable bounded = boundPageable(pageable);
        return triggerRepository.findByUserId(userId, bounded)
                .map(t -> WebhookTriggerResponse.fromEntity(t, null));
    }

    @Transactional(readOnly = true)
    public Page<WebhookTriggerResponse> listTriggersForWorkflow(Long workflowId, Pageable pageable) {
        Long userId = requireCurrentUserId();
        Pageable bounded = boundPageable(pageable);
        return triggerRepository.findByWorkflowIdAndUserId(workflowId, userId, bounded)
                .map(t -> WebhookTriggerResponse.fromEntity(t, null));
    }

    @Transactional(readOnly = true)
    public WebhookTriggerResponse getTrigger(Long triggerId) {
        Long userId = requireCurrentUserId();
        WebhookTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new WebhookTriggerNotFoundException("Webhook trigger not found: " + triggerId));
        return WebhookTriggerResponse.fromEntity(entity, null);
    }

    @Transactional
    public WebhookTriggerResponse setEnabled(Long triggerId, boolean enabled) {
        Long userId = requireCurrentUserId();
        WebhookTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new WebhookTriggerNotFoundException("Webhook trigger not found: " + triggerId));
        entity.setEnabled(enabled);
        entity.setUpdatedAt(System.currentTimeMillis());
        return WebhookTriggerResponse.fromEntity(triggerRepository.save(entity), null);
    }

    @Transactional
    public void deleteTrigger(Long triggerId) {
        Long userId = requireCurrentUserId();
        WebhookTrigger entity = triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new WebhookTriggerNotFoundException("Webhook trigger not found: " + triggerId));
        triggerRepository.delete(entity);
    }

    @Transactional(readOnly = true)
    public Page<WebhookDeliveryResponse> listDeliveries(Long triggerId, Pageable pageable) {
        Long userId = requireCurrentUserId();
        triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new WebhookTriggerNotFoundException("Webhook trigger not found: " + triggerId));
        Pageable bounded = boundPageable(pageable);
        return deliveryRepository.findByTriggerIdOrderByReceivedAtDescIdDesc(triggerId, bounded)
                .map(WebhookDeliveryResponse::fromEntity);
    }

    public WebhookIngressResponse ingestWebhook(
            String rawTriggerKey,
            String signatureHeader,
            String timestampHeader,
            String deliveryIdHeader,
            String eventTypeHeader,
            byte[] rawBody
    ) {
        if (rawBody != null && rawBody.length > WebhookSecurityValidator.MAX_PAYLOAD_BYTES) {
            recordIngressOutcome("invalid_payload");
            throw new WebhookValidationException(
                    "Webhook payload exceeds maximum size of " + WebhookSecurityValidator.MAX_PAYLOAD_BYTES + " bytes"
            );
        }

        String triggerKey = WebhookSecurityValidator.normalizeAndValidateTriggerKey(rawTriggerKey);
        WebhookTrigger trigger = triggerRepository.findByTriggerKey(triggerKey)
                .orElseThrow(() -> new WebhookTriggerNotFoundException("Webhook trigger not found: " + triggerKey));

        if (!trigger.isEnabled()) {
            recordIngressOutcome("disabled");
            throw new WebhookTriggerConflictException("Webhook trigger '" + triggerKey + "' is disabled");
        }

        // Authenticate signature and replay window BEFORE checking eventType or parsing payload
        long timestampSec;
        try {
            timestampSec = WebhookSecurityValidator.parseAndVerifyTimestamp(
                    timestampHeader, trigger.getReplayWindowSeconds(), Instant.now()
            );
            String plainSecret = secretCipher.decrypt(
                    trigger.getEncryptedSecret(),
                    trigger.getSecretIv(),
                    trigger.getSecretKeyVersion()
            );
            WebhookSecurityValidator.verifyHmacSignature(plainSecret, timestampSec, rawBody, signatureHeader);
        } catch (WebhookUnauthorizedException ex) {
            recordIngressOutcome("unauthorized");
            throw ex;
        }

        if (eventTypeHeader != null && !eventTypeHeader.isBlank()) {
            String normalizedEvent = WebhookSecurityValidator.normalizeAndValidateEventType(eventTypeHeader);
            if (!trigger.getEventType().equals(normalizedEvent)) {
                recordIngressOutcome("rejected");
                throw new WebhookValidationException(
                        "Event type '" + normalizedEvent + "' does not match trigger eventType '" + trigger.getEventType() + "'"
                );
            }
        }

        String deliveryId = WebhookSecurityValidator.validateDeliveryId(deliveryIdHeader);

        Map<String, Object> payloadMap;
        try {
            payloadMap = WebhookSecurityValidator.parseAndValidatePayload(rawBody);
        } catch (WebhookValidationException ex) {
            recordIngressOutcome("invalid_payload");
            throw ex;
        }

        // Serialize payload to JSON for durable storage
        String payloadJson;
        try {
            payloadJson = JSON_MAPPER.writeValueAsString(payloadMap);
        } catch (Exception ex) {
            recordIngressOutcome("invalid_payload");
            throw new WebhookValidationException("Failed to serialize webhook payload");
        }

        // Atomically claim (trigger_id, delivery_id) for idempotency
        WebhookDelivery claimed;
        try {
            claimed = requiresNewTx.execute(status -> {
                WebhookDelivery d = WebhookDelivery.builder()
                        .triggerId(trigger.getId())
                        .deliveryId(deliveryId)
                        .eventType(trigger.getEventType())
                        .requestTimestamp(timestampSec)
                        .status(WebhookDeliveryStatus.ACCEPTED)
                        .receivedAt(System.currentTimeMillis())
                        .payloadJson(payloadJson)
                        .maxAttempts(maxAttempts) // from dispatcher config, but we don't have it here; use default
                        .nextAttemptAt(Instant.now())
                        .build();
                return deliveryRepository.saveAndFlush(d);
            });
        } catch (DataIntegrityViolationException ex) {
            Optional<WebhookDelivery> existing = deliveryRepository.findByTriggerIdAndDeliveryId(trigger.getId(), deliveryId);
            if (existing.isPresent() && existing.get().getStatus() == WebhookDeliveryStatus.FAILED) {
                recordIngressOutcome("duplicate_failed");
                throw new WebhookTriggerConflictException(
                        "Webhook delivery '" + deliveryId + "' previously failed dispatch; retry with a new delivery ID"
                );
            }
            recordIngressOutcome("duplicate");
            return WebhookIngressResponse.builder()
                    .triggerKey(triggerKey)
                    .deliveryId(deliveryId)
                    .status(WebhookDeliveryStatus.DUPLICATE)
                    .executionId(existing.map(WebhookDelivery::getExecutionId).orElse(null))
                    .duplicate(true)
                    .build();
        }

        // Synchronously attempt dispatch via dispatcher (single-row claim + dispatch)
        // Per-ingest worker identity: claim fencing must distinguish this invocation's claim
        // from any other (poller or concurrent ingress) claim on the same delivery.
        String workerId = "webhook-worker-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        var dispatchOutcome = deliveryDispatcher.dispatchById(claimed.getId(), workerId);

        WebhookIngressResponse response;
        switch (dispatchOutcome.status()) {
            case DISPATCHED -> {
                recordIngressOutcome("dispatched");
                response = WebhookIngressResponse.builder()
                        .triggerKey(triggerKey)
                        .deliveryId(deliveryId)
                        .status(WebhookDeliveryStatus.DISPATCHED)
                        .executionId(dispatchOutcome.executionId())
                        .duplicate(false)
                        .build();
            }
            case ACCEPTED -> {
                // Transient failure, retry scheduled by poller
                recordIngressOutcome("accepted_retry_scheduled");
                log.info("Webhook delivery accepted, retry scheduled: triggerKey={}, deliveryId={}", triggerKey, deliveryId);
                response = WebhookIngressResponse.builder()
                        .triggerKey(triggerKey)
                        .deliveryId(deliveryId)
                        .status(WebhookDeliveryStatus.ACCEPTED)
                        .executionId(null)
                        .duplicate(false)
                        .build();
            }
            case FAILED -> {
                recordIngressOutcome("dispatch_failed");
                log.warn("Webhook dispatch failed permanently: triggerKey={}, deliveryId={}, reason={}",
                        triggerKey, deliveryId, dispatchOutcome.terminalException() != null ? dispatchOutcome.terminalException().getMessage() : "unknown");
                RuntimeException terminal = dispatchOutcome.terminalException();
                if (terminal instanceof WebhookTriggerConflictException conflict) {
                    throw conflict;
                }
                if (terminal instanceof WebhookValidationException validation) {
                    throw validation;
                }
                if (terminal instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new WebhookTriggerConflictException("Webhook dispatch failed");
            }
            default -> {
                recordIngressOutcome("rejected");
                throw new WebhookTriggerConflictException("Webhook delivery not eligible for dispatch");
            }
        }
        return response;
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

    private void recordIngressOutcome(String outcome) {
        if (meterRegistry != null) {
            Counter.builder("orynx.webhooks.ingress.total")
                    .tag("outcome", outcome)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
