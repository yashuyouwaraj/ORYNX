package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.webhook.WebhookValidationException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dispatches claimed webhook deliveries through the orchestrator's idempotent workflow
 * execution path and handles retry/terminal transitions and crash-recovery polling.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebhookDeliveryDispatcher {

    public record DispatchOutcome(
            WebhookDeliveryStatus status,
            Long executionId,
            RuntimeException terminalException
    ) {}

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final WebhookTriggerRepository triggerRepository;
    private final WebhookDeliveryStore deliveryStore;
    private final WorkflowService workflowService;

    // Package-private for testing
    WebhookDeliveryStore getDeliveryStore() {
        return deliveryStore;
    }

    @Value("${orynx.webhooks.batch-size:20}")
    private int batchSize = 20;

    @Getter
    @Value("${orynx.webhooks.lease-seconds:30}")
    private long leaseSeconds = 30L;

    @Getter
    @Value("${orynx.webhooks.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${orynx.webhooks.base-backoff-ms:2000}")
    private long baseBackoffMs = 2_000L;

    @Value("${orynx.webhooks.max-backoff-ms:60000}")
    private long maxBackoffMs = 60_000L;

    // Claim fencing is keyed on worker identity, so each dispatch invocation must use a fresh
    // identity. A bean-scoped constant would let a stale claim from one invocation finalize or
    // clobber a newer claim made by another invocation that happens to share the id.
    private static String newWorkerId() {
        return "webhook-worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public int pollAndDispatchOnce() {
        return pollAndDispatchOnce(newWorkerId());
    }

    public int pollAndDispatchOnce(String workerId) {
        List<WebhookDeliveryStore.WebhookDeliveryRecord> claimed =
                deliveryStore.claimBatch(workerId, batchSize, leaseSeconds);
        int dispatchedCount = 0;
        for (WebhookDeliveryStore.WebhookDeliveryRecord rec : claimed) {
            DispatchOutcome outcome = dispatchClaimedDelivery(rec, workerId);
            if (outcome.status() == WebhookDeliveryStatus.DISPATCHED) {
                dispatchedCount++;
            }
        }
        return dispatchedCount;
    }

    public DispatchOutcome dispatchById(long deliveryId) {
        return dispatchById(deliveryId, newWorkerId());
    }

    public DispatchOutcome dispatchById(long deliveryId, String workerId) {
        var claimedOpt = deliveryStore.claimById(deliveryId, workerId, leaseSeconds);
        if (claimedOpt.isEmpty()) {
            // The row may already be claimed by the poller, already dispatched, or waiting for a
            // retry window. Report the actual durable state instead of a spurious conflict so the
            // provider does not redeliver under a new delivery id.
            return deliveryStore.findState(deliveryId)
                    .map(state -> switch (state.status()) {
                        case DISPATCHED -> new DispatchOutcome(
                                WebhookDeliveryStatus.DISPATCHED, state.executionId(), null);
                        case CLAIMED, ACCEPTED -> new DispatchOutcome(
                                WebhookDeliveryStatus.ACCEPTED, state.executionId(), null);
                        case FAILED -> new DispatchOutcome(
                                WebhookDeliveryStatus.FAILED, state.executionId(),
                                new WebhookTriggerConflictException(
                                        "Webhook delivery '" + deliveryId + "' previously failed dispatch"));
                        default -> new DispatchOutcome(WebhookDeliveryStatus.REJECTED, state.executionId(),
                                new WebhookValidationException("Delivery not eligible for dispatch: " + deliveryId));
                    })
                    .orElseGet(() -> new DispatchOutcome(WebhookDeliveryStatus.REJECTED, null,
                            new WebhookValidationException("Delivery not found: " + deliveryId)));
        }
        return dispatchClaimedDelivery(claimedOpt.get(), workerId);
    }

    DispatchOutcome dispatchClaimedDelivery(
            WebhookDeliveryStore.WebhookDeliveryRecord rec,
            String workerId
    ) {
        try {
            WebhookTrigger trigger = triggerRepository.findById(rec.triggerId()).orElse(null);
            if (trigger == null) {
                WebhookValidationException notFound =
                        new WebhookValidationException("Webhook trigger not found: " + rec.triggerId());
                deliveryStore.markFailed(rec.id(), workerId, rec.attemptCount() + 1, notFound.getMessage());
                return new DispatchOutcome(WebhookDeliveryStatus.FAILED, null, notFound);
            }
            if (!trigger.isEnabled()) {
                WebhookValidationException disabled =
                        new WebhookValidationException("Webhook trigger '" + trigger.getTriggerKey() + "' is disabled");
                deliveryStore.markFailed(rec.id(), workerId, rec.attemptCount() + 1, disabled.getMessage());
                return new DispatchOutcome(WebhookDeliveryStatus.FAILED, null, disabled);
            }

            Map<String, Object> payloadMap = new LinkedHashMap<>(parseStoredPayload(rec.payloadJson()));
            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();

            // Add _trigger metadata without discarding the provider payload
            if (!payloadMap.containsKey("_trigger")) {
                Map<String, Object> triggerMeta = new LinkedHashMap<>();
                triggerMeta.put("source", "WEBHOOK");
                triggerMeta.put("triggerId", trigger.getId());
                triggerMeta.put("externalId", rec.deliveryId());
                payloadMap.put("_trigger", triggerMeta);
            }
            if (!payloadMap.isEmpty()) {
                startReq.setInput(payloadMap);
            }

            String idempotencyKey = buildIdempotencyKey(trigger.getId(), rec.deliveryId());
            WorkflowExecutionResponse execution = workflowService.startTriggeredExecution(
                    trigger.getWorkflowId(),
                    startReq,
                    trigger.getUserId(),
                    false,
                    idempotencyKey,
                    "WEBHOOK"
            );

            deliveryStore.markDispatched(rec.id(), workerId, execution.getId());
            log.info("Webhook delivery dispatched: triggerKey={}, deliveryId={}, executionId={}",
                    trigger.getTriggerKey(), rec.deliveryId(), execution.getId());
            return new DispatchOutcome(WebhookDeliveryStatus.DISPATCHED, execution.getId(), null);
        } catch (WorkflowNotFoundException | IllegalArgumentException | WebhookValidationException ex) {
            int nextAttempt = attemptNumber(rec);
            deliveryStore.markFailed(rec.id(), workerId, nextAttempt, ex.getMessage());
            log.warn("Permanent webhook delivery dispatch failure: deliveryId={}, reason={}",
                    rec.deliveryId(), ex.getMessage());
            return new DispatchOutcome(WebhookDeliveryStatus.FAILED, null, ex);
        } catch (RuntimeException ex) {
            int nextAttempt = attemptNumber(rec);
            // Concurrency/state conflicts preserve the pre-M0 terminal contract; other runtime
            // failures (DB/network/optimistic-lock) are retryable.
            boolean permanent = ex instanceof IllegalStateException && isPermanentStateConflict(ex.getMessage());
            if (permanent || nextAttempt >= rec.maxAttempts()) {
                deliveryStore.markFailed(rec.id(), workerId, nextAttempt, ex.getMessage());
                log.error("Webhook delivery dispatch exhausted retries: deliveryId={}, attempts={}, reason={}",
                        rec.deliveryId(), nextAttempt, ex.getMessage());
                return new DispatchOutcome(WebhookDeliveryStatus.FAILED, null, ex);
            }
            long delayMs = computeBackoffMs(nextAttempt);
            Instant nextAttemptAt = Instant.now().plusMillis(delayMs);
            deliveryStore.markRetryWait(rec.id(), workerId, nextAttempt, nextAttemptAt, ex.getMessage());
            log.warn("Transient webhook delivery dispatch failure (retry scheduled): deliveryId={}, attempt={}, delayMs={}",
                    rec.deliveryId(), nextAttempt, delayMs);
            return new DispatchOutcome(WebhookDeliveryStatus.ACCEPTED, null, null);
        }
    }

    private boolean isPermanentStateConflict(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("reached maxConcurrentExecutions")
                || message.contains("concurrent execution forbidden")
                || message.contains("already RUNNING")
                || message.contains("workflow is PAUSED")
                || message.contains("terminal state FAILED");
    }

    private Map<String, Object> parseStoredPayload(String payloadJson) {        if (payloadJson == null || payloadJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(payloadJson, new TypeReference<Map<String, Object>>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception ex) {
            throw new WebhookValidationException("Stored webhook payload is invalid JSON");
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

    /** Claim acquisition already counted this attempt; never add a second increment. */
    private static int attemptNumber(WebhookDeliveryStore.WebhookDeliveryRecord rec) {
        return Math.max(1, rec.attemptCount());
    }

    private String buildIdempotencyKey(Long triggerId, String deliveryId) {
        // "webhook:" + triggerId + ":" + sha256hex(deliveryId).substring(0,32)
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(deliveryId.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return "webhook:" + triggerId + ":" + hex.substring(0, 32);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }
}