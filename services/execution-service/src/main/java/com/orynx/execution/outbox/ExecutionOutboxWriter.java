package com.orynx.execution.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.observability.ExecutionKafkaTracePropagator;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Step 33B: Transactional outbox writer for execution-service.
 *
 * <p>Requires an active enclosing database transaction ({@link Propagation#MANDATORY}) so
 * checkpoint/coordination mutations and outbox rows commit or roll back atomically.
 *
 * <p>Allocates per-workflow {@code aggregate_sequence} monotonically by locking and
 * incrementing {@code workflow_execution_coordination.outbox_sequence} inside the same
 * transaction (falling back to a workflow-scoped PostgreSQL transactional advisory lock
 * if no coordination row exists). Because the row lock is held until commit/rollback,
 * allocation order is strictly identical to commit order under parallel DAG execution.
 */
@Service
@Slf4j
public class ExecutionOutboxWriter {

    private static final String ALLOCATE_COORDINATION_SEQ_SQL = """
            UPDATE workflow_execution_coordination
            SET outbox_sequence = outbox_sequence + 1
            WHERE execution_id = :executionId
            RETURNING outbox_sequence
            """;

    private static final String ADVISORY_LOCK_SQL = """
            SELECT pg_advisory_xact_lock(hashtext('exec_outbox:' || :aggregateId))
            """;

    private static final String FALLBACK_MAX_SEQ_SQL = """
            SELECT COALESCE(MAX(aggregate_sequence), 0) + 1
            FROM execution_outbox_events
            WHERE aggregate_id = :aggregateId
            """;

    private final ExecutionOutboxRepository outboxRepository;
    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ExecutionOutboxProperties properties;
    private final ObjectProvider<ExecutionOutboxRelay> relayProvider;
    private final Clock clock;

    @Autowired
    public ExecutionOutboxWriter(
            ExecutionOutboxRepository outboxRepository,
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ExecutionOutboxProperties properties,
            ObjectProvider<ExecutionOutboxRelay> relayProvider
    ) {
        this(outboxRepository, jdbcTemplate, objectMapper, properties, relayProvider, Clock.systemUTC());
    }

    public ExecutionOutboxWriter(
            ExecutionOutboxRepository outboxRepository,
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ExecutionOutboxProperties properties,
            ObjectProvider<ExecutionOutboxRelay> relayProvider,
            Clock clock
    ) {
        this.outboxRepository = outboxRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.relayProvider = relayProvider;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public boolean isWriteEnabled() {
        return properties != null && properties.isWriteEnabled();
    }

    /**
     * Atomically enqueues an execution domain event into {@code execution_outbox_events}
     * within the caller's active database transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ExecutionOutboxEvent enqueue(ExecutionOutboxSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("ExecutionOutboxSpec must not be null");
        }
        if (!isWriteEnabled()) {
            throw new ExecutionOutboxDisabledException(
                    "Execution outbox writes are disabled (drain mode active); refusing to commit state transition without durable outbox capture for eventId="
                            + spec.eventId()
            );
        }
        if (spec.eventId() == null || spec.eventId().isBlank()) {
            throw new IllegalArgumentException("Outbox eventId must not be null or blank");
        }
        if (spec.aggregateId() == null || spec.aggregateId().isBlank()) {
            throw new IllegalArgumentException("Outbox aggregateId must not be null or blank");
        }
        if (spec.topic() == null || spec.topic().isBlank()) {
            throw new IllegalArgumentException("Outbox topic must not be null or blank");
        }

        // Idempotent guard within transaction for identical eventId
        ExecutionOutboxEvent existing = outboxRepository.findByEventId(spec.eventId()).orElse(null);
        if (existing != null) {
            log.debug("Skipping duplicate execution outbox enqueue for eventId={}", spec.eventId());
            return existing;
        }

        String payloadJson = serializePayload(spec.payload());
        String headersJson = captureHeadersJson(spec.eventId(), spec.aggregateId());
        long sequence = allocateAggregateSequence(spec.aggregateId());
        Instant now = clock.instant();
        int maxAttempts = properties != null ? Math.max(1, properties.getRelay().getMaxAttempts()) : 10;

        ExecutionOutboxEvent row = ExecutionOutboxEvent.builder()
                .eventId(spec.eventId())
                .aggregateType(spec.aggregateType())
                .aggregateId(spec.aggregateId())
                .aggregateSequence(sequence)
                .eventType(spec.eventType())
                .topic(spec.topic())
                .partitionKey(spec.partitionKey())
                .payloadJson(payloadJson)
                .headersJson(headersJson)
                .status(ExecutionOutboxStatus.PENDING)
                .attemptCount(0)
                .maxAttempts(maxAttempts)
                .nextAttemptAt(now)
                .replayCount(0)
                .createdAt(now)
                .updatedAt(now)
                .build();

        ExecutionOutboxEvent saved = outboxRepository.save(row);
        registerPostCommitWakeup();
        log.debug("Enqueued execution outbox event id={} eventId={} topic={} aggregateId={} seq={}",
                saved.getId(), saved.getEventId(), saved.getTopic(), saved.getAggregateId(), saved.getAggregateSequence());
        return saved;
    }

    private long allocateAggregateSequence(String aggregateId) {
        Long executionId = parseWorkflowId(aggregateId);
        if (executionId != null) {
            List<Long> seqs = jdbcTemplate.queryForList(
                    ALLOCATE_COORDINATION_SEQ_SQL,
                    new MapSqlParameterSource("executionId", executionId),
                    Long.class
            );
            if (!seqs.isEmpty() && seqs.get(0) != null) {
                return seqs.get(0);
            }
        }
        // Fallback when no coordination row exists (e.g. isolated test or missing row):
        // serialize on workflow-scoped transaction advisory lock so concurrent inserts remain monotonic.
        MapSqlParameterSource params = new MapSqlParameterSource("aggregateId", aggregateId);
        jdbcTemplate.query(ADVISORY_LOCK_SQL, params, rs -> null);
        Long nextSeq = jdbcTemplate.queryForObject(FALLBACK_MAX_SEQ_SQL, params, Long.class);
        return nextSeq != null ? nextSeq : 1L;
    }

    private Long parseWorkflowId(String aggregateId) {
        try {
            return Long.parseLong(aggregateId);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String serializePayload(Object payload) {
        if (payload == null) {
            throw new IllegalArgumentException("Outbox payload must not be null");
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize execution outbox payload: " + e.getMessage(), e);
        }
    }

    private String captureHeadersJson(String eventId, String aggregateId) {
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

        putSanitized(headers, ExecutionKafkaTracePropagator.HEADER_CORRELATION_ID,
                MDC.get(ExecutionKafkaTracePropagator.MDC_CORRELATION_ID));
        putSanitized(headers, ExecutionKafkaTracePropagator.HEADER_REQUEST_ID,
                MDC.get(ExecutionKafkaTracePropagator.MDC_REQUEST_ID));
        String workflowIdHeader = MDC.get(ExecutionKafkaTracePropagator.MDC_WORKFLOW_ID);
        putSanitized(headers, ExecutionKafkaTracePropagator.HEADER_WORKFLOW_ID,
                workflowIdHeader != null ? workflowIdHeader : aggregateId);
        putSanitized(headers, ExecutionKafkaTracePropagator.HEADER_EXECUTION_ID,
                MDC.get(ExecutionKafkaTracePropagator.MDC_EXECUTION_ID));
        putSanitized(headers, ExecutionKafkaTracePropagator.HEADER_EVENT_ID, eventId);

        if (headers.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(headers);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize execution outbox headers JSON: {}", e.getMessage());
            return null;
        }
    }

    private void putSanitized(Map<String, String> target, String headerName, String rawValue) {
        String safe = ExecutionObservabilitySanitizer.sanitizeCorrelationId(rawValue);
        if (safe != null) {
            target.put(headerName, safe);
        }
    }

    private void registerPostCommitWakeup() {
        if (relayProvider == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    ExecutionOutboxRelay relay = relayProvider.getIfAvailable();
                    if (relay != null) {
                        relay.triggerAsyncWakeup();
                    }
                }
            });
        }
    }
}
