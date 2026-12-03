package com.orynx.orchestrator.outbox;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentMessageEvent;
import com.orynx.orchestrator.common.observability.KafkaTraceContextPropagator;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.event.dto.WorkflowCancelledEvent;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import com.orynx.orchestrator.event.dto.WorkflowResumedEvent;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import io.opentelemetry.api.trace.Span;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Step 33A: Decoupled transactional outbox relay implementing:
 *   Short Claim TX (SKIP LOCKED + per-aggregate head-of-line)
 *   -> Lock-free synchronous broker-confirmed Kafka publish
 *   -> Fenced Finalize TX (WHERE id = ? AND status = 'CLAIMED' AND locked_by = ?)
 */
@Component
@Slf4j
public class OrchestratorOutboxRelay {

    private static final int MAX_ERROR_LENGTH = 512;
    private static final TypeReference<Map<String, String>> HEADER_MAP_TYPE = new TypeReference<>() {};

    private final OrchestratorOutboxStore outboxStore;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final OutboxProperties properties;
    private final ObjectMapper objectMapper;
    private final OutboxMetrics outboxMetrics;
    private final Clock clock;
    private final String relayId;

    private final ReentrantLock pollLock = new ReentrantLock();
    private final AtomicBoolean wakeupScheduled = new AtomicBoolean(false);
    private final ExecutorService wakeupExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "orynx-outbox-wakeup");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public OrchestratorOutboxRelay(
            OrchestratorOutboxStore outboxStore,
            KafkaTemplate<String, Object> kafkaTemplate,
            OutboxProperties properties,
            ObjectMapper objectMapper,
            @Autowired(required = false) OutboxMetrics outboxMetrics
    ) {
        this(outboxStore, kafkaTemplate, properties, objectMapper, outboxMetrics,
                Clock.systemUTC(), "orchestrator-relay-" + UUID.randomUUID().toString().substring(0, 8));
    }

    public OrchestratorOutboxRelay(
            OrchestratorOutboxStore outboxStore,
            KafkaTemplate<String, Object> kafkaTemplate,
            OutboxProperties properties,
            ObjectMapper objectMapper,
            OutboxMetrics outboxMetrics,
            Clock clock,
            String relayId
    ) {
        this.outboxStore = outboxStore;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.outboxMetrics = outboxMetrics;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.relayId = relayId;
    }

    public String getRelayId() {
        return relayId;
    }

    /**
     * Coalesced non-blocking wakeup invoked from TransactionSynchronization.afterCommit().
     */
    public void triggerAsyncWakeup() {
        if (!properties.isRelayEnabled()) {
            return;
        }
        if (wakeupScheduled.compareAndSet(false, true)) {
            try {
                wakeupExecutor.execute(() -> {
                    try {
                        pollAndDispatch();
                    } catch (Throwable t) {
                        log.warn("Outbox async wakeup tick encountered error: {}", t.getMessage());
                    } finally {
                        wakeupScheduled.set(false);
                    }
                });
            } catch (Exception e) {
                wakeupScheduled.set(false);
            }
        }
    }

    @Scheduled(fixedDelayString = "${orynx.outbox.relay.poll-interval-ms:1000}")
    public void scheduledPoll() {
        if (!properties.isRelayEnabled()) {
            return;
        }
        try {
            pollAndDispatch();
        } catch (Throwable t) {
            log.error("Unhandled error during scheduled outbox relay poll: {}", t.getMessage(), t);
        }
    }

    /**
     * Executes up to maxBatchesPerTick batches while full batches succeed.
     * Non-blocking JVM-level lock prevents scheduledPoll and triggerAsyncWakeup
     * from overlapping on the same instance.
     *
     * @return total events successfully published during this tick
     */
    public int pollAndDispatch() {
        if (!properties.isRelayEnabled()) {
            return 0;
        }
        if (!pollLock.tryLock()) {
            log.debug("Skipping overlapping outbox poll tick on relayId={}; another poll is active", relayId);
            return 0;
        }
        try {
            int batchSize = Math.max(1, properties.getRelay().getBatchSize());
            int maxBatches = Math.max(1, properties.getRelay().getMaxBatchesPerTick());
            int totalPublished = 0;

            for (int batchNum = 0; batchNum < maxBatches; batchNum++) {
                BatchOutcome outcome = processSingleBatch(batchSize);
                totalPublished += outcome.publishedCount();
                if (outcome.claimedCount() < batchSize || outcome.abortedOnBrokerOutage()) {
                    break;
                }
            }
            return totalPublished;
        } finally {
            pollLock.unlock();
        }
    }

    public BatchOutcome processSingleBatch(int batchSize) {
        String claimToken = relayId + ":" + UUID.randomUUID().toString().substring(0, 8);
        return processSingleBatch(batchSize, claimToken);
    }

    BatchOutcome processSingleBatch(int batchSize, String claimToken) {
        Instant claimNow = clock.instant();
        List<OrchestratorOutboxEvent> claimed = outboxStore.claimNextBatch(
                claimToken,
                batchSize,
                properties.getRelay().getLeaseDurationSeconds(),
                claimNow
        );
        if (claimed == null || claimed.isEmpty()) {
            return new BatchOutcome(0, 0, false);
        }

        int publishedCount = 0;
        boolean abortedOnBrokerOutage = false;
        long safetyMarginSeconds = Math.max(0L, properties.getRelay().getLeaseSafetyMarginSeconds());

        for (int i = 0; i < claimed.size(); i++) {
            OrchestratorOutboxEvent row = claimed.get(i);
            Instant now = clock.instant();

            // Pre-send lease guard: do not send if our lease is expired or within safety margin
            if (row.getLockedUntil() != null
                    && !now.isBefore(row.getLockedUntil().minusSeconds(safetyMarginSeconds))) {
                log.warn("Pre-send lease guard skipped outbox id={} eventId={} (lockedUntil={}, now={}); deferring to lease recovery",
                        row.getId(), row.getEventId(), row.getLockedUntil(), now);
                continue;
            }

            try {
                publishSynchronously(row);
                Instant finalizedAt = clock.instant();
                boolean updated = outboxStore.markPublishedFenced(row.getId(), claimToken, finalizedAt);
                if (updated) {
                    publishedCount++;
                    long latencyMs = row.getCreatedAt() != null
                            ? Math.max(0L, finalizedAt.toEpochMilli() - row.getCreatedAt().toEpochMilli())
                            : 0L;
                    if (outboxMetrics != null) {
                        outboxMetrics.recordPublished(row.getTopic(), latencyMs);
                    }
                    log.debug("Published outbox event id={} eventId={} topic={} aggregateId={}",
                            row.getId(), row.getEventId(), row.getTopic(), row.getAggregateId());
                } else {
                    log.warn("Fenced finalize rejected for outbox id={} eventId={} (claimToken={}): lease was reclaimed",
                            row.getId(), row.getEventId(), claimToken);
                    if (outboxMetrics != null) {
                        outboxMetrics.recordFencedFinalize(row.getTopic());
                    }
                }
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                handlePublishFailure(row, claimToken, ex);

                if (OutboxRetryPolicy.isBrokerOutageOrTimeout(ex)) {
                    abortedOnBrokerOutage = true;
                    if (i + 1 < claimed.size()) {
                        List<Long> remainingIds = new ArrayList<>();
                        for (int j = i + 1; j < claimed.size(); j++) {
                            remainingIds.add(claimed.get(j).getId());
                        }
                        int released = outboxStore.releaseUnprocessedFenced(remainingIds, claimToken, clock.instant());
                        if (outboxMetrics != null && released > 0) {
                            outboxMetrics.recordBatchReleased(released);
                        }
                        log.warn("Fail-fast batch abort after broker outage/timeout on outbox id={}; released {} unprocessed row(s)",
                                row.getId(), released);
                    }
                    break;
                }
            }
        }

        return new BatchOutcome(claimed.size(), publishedCount, abortedOnBrokerOutage);
    }

    private void publishSynchronously(OrchestratorOutboxEvent row) throws Exception {
        Object typedPayload = deserializePayload(row);
        ProducerRecord<String, Object> record = new ProducerRecord<>(
                row.getTopic(),
                row.getPartitionKey(),
                typedPayload
        );
        attachStoredHeaders(record, row.getHeadersJson());

        CompletableFuture<SendResult<String, Object>> future = kafkaTemplate.send(record);
        if (future == null) {
            throw new IllegalStateException("KafkaTemplate.send returned null future for outbox id=" + row.getId());
        }
        long timeoutMs = Math.max(500L, properties.getRelay().getSendTimeoutMs());
        future.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void handlePublishFailure(OrchestratorOutboxEvent row, String claimToken, Exception ex) {
        int nextAttempt = (row.getAttemptCount() != null ? row.getAttemptCount() : 0) + 1;
        int maxAttempts = row.getMaxAttempts() != null && row.getMaxAttempts() >= 1
                ? row.getMaxAttempts()
                : Math.max(1, properties.getRelay().getMaxAttempts());
        String sanitizedError = sanitizeError(ex);
        Instant now = clock.instant();

        boolean nonRetryable = OutboxRetryPolicy.isNonRetryable(ex);
        if (nonRetryable || nextAttempt >= maxAttempts) {
            boolean updated = outboxStore.markDeadLetteredFenced(row.getId(), claimToken, nextAttempt, sanitizedError, now);
            if (updated) {
                if (outboxMetrics != null) {
                    outboxMetrics.recordDeadLettered(row.getTopic());
                }
                log.error("Outbox event id={} eventId={} topic={} moved to DEAD_LETTERED (attempts={}/{}, nonRetryable={}): {}",
                        row.getId(), row.getEventId(), row.getTopic(), nextAttempt, maxAttempts, nonRetryable, sanitizedError);
            } else if (outboxMetrics != null) {
                outboxMetrics.recordFencedFinalize(row.getTopic());
            }
            return;
        }

        long backoffMs = OutboxRetryPolicy.computeBackoffMs(
                nextAttempt,
                properties.getRelay().getInitialBackoffMs(),
                properties.getRelay().getMaxBackoffMs(),
                properties.getRelay().getBackoffMultiplier(),
                null
        );
        Instant nextAttemptAt = now.plusMillis(backoffMs);
        boolean updated = outboxStore.markRetryWaitFenced(
                row.getId(), claimToken, nextAttempt, nextAttemptAt, sanitizedError, now);
        if (updated) {
            if (outboxMetrics != null) {
                outboxMetrics.recordRetry(row.getTopic());
            }
            log.warn("Outbox event id={} eventId={} topic={} scheduled for RETRY_WAIT (attempt {}/{}, backoffMs={}): {}",
                    row.getId(), row.getEventId(), row.getTopic(), nextAttempt, maxAttempts, backoffMs, sanitizedError);
        } else if (outboxMetrics != null) {
            outboxMetrics.recordFencedFinalize(row.getTopic());
        }
    }

    private Object deserializePayload(OrchestratorOutboxEvent row) throws Exception {
        Class<?> targetClass = resolvePayloadClass(row.getEventType());
        return objectMapper.readValue(row.getPayloadJson(), targetClass);
    }

    private Class<?> resolvePayloadClass(String eventType) {
        if (eventType == null) {
            throw new IllegalArgumentException("Outbox eventType is null");
        }
        return switch (eventType) {
            case "WorkflowExecutionRequestEvent" -> WorkflowExecutionRequestEvent.class;
            case "WorkflowCancelledEvent" -> WorkflowCancelledEvent.class;
            case "WorkflowPausedEvent" -> WorkflowPausedEvent.class;
            case "WorkflowResumedEvent" -> WorkflowResumedEvent.class;
            case "AgentMessageEvent" -> AgentMessageEvent.class;
            default -> throw new IllegalArgumentException("Unsupported outbox eventType: " + eventType);
        };
    }

    private void attachStoredHeaders(ProducerRecord<String, Object> record, String headersJson) {
        if (headersJson == null || headersJson.isBlank()) {
            return;
        }
        try {
            Map<String, String> headers = objectMapper.readValue(headersJson, HEADER_MAP_TYPE);
            if (headers != null) {
                headers.forEach((k, v) -> {
                    if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                        record.headers().remove(k);
                        record.headers().add(k, v.getBytes(StandardCharsets.UTF_8));
                    }
                });
                // Drop malformed traceparent so TraceContextProducerInterceptor does not forward corrupt trace context
                if (record.headers().lastHeader(KafkaTraceContextPropagator.HEADER_TRACEPARENT) != null) {
                    boolean validTrace = Span.fromContext(KafkaTraceContextPropagator.extract(record.headers()))
                            .getSpanContext()
                            .isValid();
                    if (!validTrace) {
                        record.headers().remove(KafkaTraceContextPropagator.HEADER_TRACEPARENT);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Ignoring malformed outbox headers_json: {}", e.getMessage());
        }
    }

    private String sanitizeError(Throwable ex) {
        String raw = ex.getClass().getSimpleName() + ": " + (ex.getMessage() != null ? ex.getMessage() : "unknown");
        String redacted = ObservabilitySanitizer.redactSensitiveText(raw);
        if (redacted == null || redacted.isBlank()) {
            return "Unknown outbox publish error";
        }
        return redacted.length() > MAX_ERROR_LENGTH ? redacted.substring(0, MAX_ERROR_LENGTH) : redacted;
    }

    @PreDestroy
    public void shutdown() {
        wakeupExecutor.shutdownNow();
    }

    public record BatchOutcome(int claimedCount, int publishedCount, boolean abortedOnBrokerOutage) {}
}
