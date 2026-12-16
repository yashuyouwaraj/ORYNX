package com.orynx.orchestrator.connector;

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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Dispatches claimed connector deliveries through WorkflowService.startTriggeredExecution
 * with worker-fenced status transitions and exponential-backoff retries.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ConnectorDeliveryDispatcher {

    public record DispatchOutcome(
            ConnectorDeliveryStatus status,
            Long executionId,
            RuntimeException terminalException
    ) {}

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ConnectorSubscriptionRepository subscriptionRepository;
    private final ConnectorDeliveryStore deliveryStore;
    private final WorkflowService workflowService;

    @Value("${orynx.connectors.batch-size:20}")
    private int batchSize = 20;

    @Getter
    @Value("${orynx.connectors.lease-seconds:30}")
    private long leaseSeconds = 30L;

    @Getter
    @Value("${orynx.connectors.max-attempts:5}")
    private int maxAttempts = 5;

    @Value("${orynx.connectors.base-backoff-ms:2000}")
    private long baseBackoffMs = 2_000L;

    @Value("${orynx.connectors.max-backoff-ms:60000}")
    private long maxBackoffMs = 60_000L;

    private static String newWorkerId() {
        return "connector-worker-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public int pollAndDispatchOnce() {
        return pollAndDispatchOnce(newWorkerId());
    }

    public int pollAndDispatchOnce(String workerId) {
        List<ConnectorDeliveryStore.ConnectorDeliveryRecord> claimed =
                deliveryStore.claimBatch(workerId, batchSize, leaseSeconds);
        int dispatchedCount = 0;
        for (ConnectorDeliveryStore.ConnectorDeliveryRecord rec : claimed) {
            DispatchOutcome outcome = dispatchClaimedDelivery(rec, workerId);
            if (outcome.status() == ConnectorDeliveryStatus.DISPATCHED) {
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
            return deliveryStore.findState(deliveryId)
                    .map(state -> switch (state.status()) {
                        case DISPATCHED -> new DispatchOutcome(
                                ConnectorDeliveryStatus.DISPATCHED, state.executionId(), null);
                        case CLAIMED, ACCEPTED -> new DispatchOutcome(
                                ConnectorDeliveryStatus.ACCEPTED, state.executionId(), null);
                        case FAILED -> new DispatchOutcome(
                                ConnectorDeliveryStatus.FAILED, state.executionId(),
                                new ConnectorConflictException(
                                        "Connector delivery '" + deliveryId + "' previously failed dispatch"));
                    })
                    .orElseGet(() -> new DispatchOutcome(ConnectorDeliveryStatus.FAILED, null,
                            new ConnectorNotFoundException("Connector delivery not found: " + deliveryId)));
        }
        return dispatchClaimedDelivery(claimedOpt.get(), workerId);
    }

    DispatchOutcome dispatchClaimedDelivery(
            ConnectorDeliveryStore.ConnectorDeliveryRecord rec,
            String workerId
    ) {
        try {
            ConnectorSubscription subscription = subscriptionRepository.findById(rec.subscriptionId()).orElse(null);
            if (subscription == null) {
                ConnectorNotFoundException notFound =
                        new ConnectorNotFoundException("Connector subscription not found: " + rec.subscriptionId());
                deliveryStore.markFailed(rec.id(), workerId, rec.attemptCount(), notFound.getMessage());
                return new DispatchOutcome(ConnectorDeliveryStatus.FAILED, null, notFound);
            }
            if (!subscription.isEnabled() || subscription.getStatus() == ConnectorSubscriptionStatus.DISABLED) {
                ConnectorValidationException disabled =
                        new ConnectorValidationException("Connector subscription '" + subscription.getSubscriptionKey() + "' is disabled");
                deliveryStore.markFailed(rec.id(), workerId, rec.attemptCount(), disabled.getMessage());
                return new DispatchOutcome(ConnectorDeliveryStatus.FAILED, null, disabled);
            }

            Map<String, Object> payloadMap = new LinkedHashMap<>(parseStoredPayload(rec.normalizedPayloadJson()));
            StartWorkflowExecutionRequest startRequest = new StartWorkflowExecutionRequest();
            startRequest.setInput(payloadMap);

            String idempotencyKey = buildIdempotencyKey(subscription.getId(), rec.externalEventId());
            String triggerSource = "CONNECTOR_" + rec.provider().name();

            WorkflowExecutionResponse execution = workflowService.startTriggeredExecution(
                    subscription.getWorkflowId(),
                    startRequest,
                    subscription.getUserId(),
                    false,
                    idempotencyKey,
                    triggerSource
            );

            deliveryStore.markDispatched(rec.id(), workerId, execution.getId());
            return new DispatchOutcome(ConnectorDeliveryStatus.DISPATCHED, execution.getId(), null);
        } catch (RuntimeException ex) {
            int attemptsUsed = rec.attemptCount();
            boolean permanent = isPermanentFailure(ex) || attemptsUsed >= rec.maxAttempts();
            if (permanent) {
                deliveryStore.markFailed(rec.id(), workerId, attemptsUsed, ex.getMessage());
                return new DispatchOutcome(ConnectorDeliveryStatus.FAILED, null, ex);
            }
            long delayMs = computeBackoffMs(attemptsUsed);
            Instant nextAttempt = Instant.now().plusMillis(delayMs);
            deliveryStore.scheduleRetry(rec.id(), workerId, attemptsUsed, nextAttempt, ex.getMessage());
            log.warn("Connector delivery {} dispatch failed on attempt {}/{}; scheduled retry at {}",
                    rec.id(), attemptsUsed, rec.maxAttempts(), nextAttempt);
            return new DispatchOutcome(ConnectorDeliveryStatus.ACCEPTED, null, null);
        }
    }

    static String buildIdempotencyKey(Long subscriptionId, String externalEventId) {
        return "connector:" + subscriptionId + ":" + sha256Hex(externalEventId).substring(0, 32);
    }

    private static boolean isPermanentFailure(RuntimeException ex) {
        return ex instanceof WorkflowNotFoundException
                || ex instanceof ConnectorValidationException
                || ex instanceof ConnectorNotFoundException
                || ex instanceof ConnectorUnauthorizedException
                || ex instanceof IllegalArgumentException
                || ex instanceof IllegalStateException;
    }

    private long computeBackoffMs(int attemptCount) {
        long shift = Math.max(0, Math.min(attemptCount - 1, 10));
        long backoff = baseBackoffMs * (1L << shift);
        return Math.min(backoff, maxBackoffMs);
    }

    private static Map<String, Object> parseStoredPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return Map.of();
        }
        try {
            return JSON_MAPPER.readValue(payloadJson, MAP_TYPE);
        } catch (Exception e) {
            throw new ConnectorValidationException("Stored normalized payload is invalid JSON");
        }
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((value != null ? value : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
