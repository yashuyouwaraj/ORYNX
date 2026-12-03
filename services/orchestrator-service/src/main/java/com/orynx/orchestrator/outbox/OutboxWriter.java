package com.orynx.orchestrator.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.observability.KafkaTraceContextPropagator;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Step 33A: Atomically persists transactional outbox records inside the caller's
 * PostgreSQL transaction, capturing W3C traceparent and sanitized MDC correlation
 * headers, and triggers a non-blocking post-commit relay wakeup.
 */
@Service
@Slf4j
public class OutboxWriter {

    public static final String AGGREGATE_TYPE_WORKFLOW = "WORKFLOW";
    public static final String AGGREGATE_TYPE_AGENT_MESSAGE = "AGENT_MESSAGE";

    private final OrchestratorOutboxRepository outboxRepository;
    private final OutboxProperties properties;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<OrchestratorOutboxRelay> relayProvider;

    @Autowired
    public OutboxWriter(
            OrchestratorOutboxRepository outboxRepository,
            OutboxProperties properties,
            ObjectMapper objectMapper,
            ObjectProvider<OrchestratorOutboxRelay> relayProvider
    ) {
        this.outboxRepository = outboxRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.relayProvider = relayProvider;
    }

    public boolean isWriteEnabled() {
        return properties.isWriteEnabled();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public OrchestratorOutboxEvent enqueue(
            String eventId,
            Long workflowId,
            String eventType,
            String topic,
            Object payload
    ) {
        String wfIdStr = workflowId != null ? String.valueOf(workflowId) : null;
        return enqueue(eventId, workflowId, AGGREGATE_TYPE_WORKFLOW, wfIdStr, wfIdStr, eventType, topic, payload);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public OrchestratorOutboxEvent enqueue(
            String eventId,
            Long workflowId,
            String aggregateType,
            String aggregateId,
            String partitionKey,
            String eventType,
            String topic,
            Object payload
    ) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("Outbox eventId must not be null or blank");
        }
        if (workflowId == null) {
            throw new IllegalArgumentException("Outbox workflowId must not be null");
        }
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("Outbox aggregateType must not be null or blank");
        }
        if (aggregateId == null || aggregateId.isBlank()) {
            throw new IllegalArgumentException("Outbox aggregateId must not be null or blank");
        }
        if (partitionKey == null || partitionKey.isBlank()) {
            throw new IllegalArgumentException("Outbox partitionKey must not be null or blank");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("Outbox eventType must not be null or blank");
        }
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Outbox topic must not be null or blank");
        }
        if (payload == null) {
            throw new IllegalArgumentException("Outbox payload must not be null");
        }

        String payloadJson = serializeJson(payload, "payload");
        String headersJson = serializeHeaders(eventId, workflowId);
        Instant now = Instant.now();

        OrchestratorOutboxEvent record = OrchestratorOutboxEvent.builder()
                .eventId(eventId)
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .eventType(eventType)
                .topic(topic)
                .partitionKey(partitionKey)
                .payloadJson(payloadJson)
                .headersJson(headersJson)
                .status(OutboxEventStatus.PENDING)
                .attemptCount(0)
                .maxAttempts(Math.max(1, properties.getRelay().getMaxAttempts()))
                .nextAttemptAt(now)
                .replayCount(0)
                .createdAt(now)
                .updatedAt(now)
                .build();

        OrchestratorOutboxEvent saved = outboxRepository.save(record);
        registerPostCommitWakeup();

        log.debug("Enqueued outbox event id={} eventId={} topic={} aggregateId={}",
                saved.getId(), eventId, topic, aggregateId);
        return saved;
    }

    private void registerPostCommitWakeup() {
        if (!properties.isRelayEnabled() || relayProvider == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    OrchestratorOutboxRelay relay = relayProvider.getIfAvailable();
                    if (relay != null) {
                        relay.triggerAsyncWakeup();
                    }
                }
            });
        } else {
            OrchestratorOutboxRelay relay = relayProvider.getIfAvailable();
            if (relay != null) {
                relay.triggerAsyncWakeup();
            }
        }
    }

    private String serializeHeaders(String eventId, Long workflowId) {
        Map<String, String> headers = new LinkedHashMap<>();
        W3CTraceContextPropagator.getInstance().inject(
                Context.current(),
                headers,
                (carrier, key, value) -> {
                    if (carrier != null && key != null && value != null && !value.isBlank()) {
                        carrier.put(key, value);
                    }
                }
        );
        putIfSanitized(headers, KafkaTraceContextPropagator.HEADER_CORRELATION_ID,
                MDC.get(KafkaTraceContextPropagator.MDC_CORRELATION_ID));
        putIfSanitized(headers, KafkaTraceContextPropagator.HEADER_REQUEST_ID,
                MDC.get(KafkaTraceContextPropagator.MDC_REQUEST_ID));
        putIfSanitized(headers, KafkaTraceContextPropagator.HEADER_WORKFLOW_ID, String.valueOf(workflowId));
        putIfSanitized(headers, KafkaTraceContextPropagator.HEADER_EXECUTION_ID,
                MDC.get(KafkaTraceContextPropagator.MDC_EXECUTION_ID));
        putIfSanitized(headers, KafkaTraceContextPropagator.HEADER_EVENT_ID, eventId);

        if (headers.isEmpty()) {
            return null;
        }
        return serializeJson(headers, "headers");
    }

    private void putIfSanitized(Map<String, String> headers, String key, String raw) {
        String safe = ObservabilitySanitizer.sanitizeCorrelationId(raw);
        if (safe != null) {
            headers.put(key, safe);
        }
    }

    private String serializeJson(Object value, String label) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize outbox " + label + " to JSON", e);
        }
    }
}
