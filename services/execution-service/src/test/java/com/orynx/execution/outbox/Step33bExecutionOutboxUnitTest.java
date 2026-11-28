package com.orynx.execution.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.TaskStartedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.observability.ExecutionKafkaTracePropagator;
import com.orynx.execution.observability.ExecutionObservabilityKafkaConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Step33bExecutionOutboxUnitTest {

    private ObjectMapper objectMapper;
    private ExecutionOutboxStore outboxStore;
    private KafkaTemplate<String, Object> kafkaTemplate;
    private ExecutionOutboxProperties properties;
    private SimpleMeterRegistry meterRegistry;
    private ExecutionOutboxMetrics metrics;
    private Clock fixedClock;
    private Instant now;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        objectMapper = new ObjectMapper();
        outboxStore = mock(ExecutionOutboxStore.class);
        kafkaTemplate = mock(KafkaTemplate.class);
        properties = new ExecutionOutboxProperties();
        meterRegistry = new SimpleMeterRegistry();
        metrics = new ExecutionOutboxMetrics(meterRegistry, null);
        now = Instant.parse("2026-11-28T12:00:00Z");
        fixedClock = Clock.fixed(now, ZoneOffset.UTC);
    }

    @Test
    void retryPolicy_computesBoundedJitteredBackoffAndClassifiesErrors() {
        Random rng = new Random(42L);
        long b1 = ExecutionOutboxRetryPolicy.computeBackoffMs(1, 1000, 60000, 2.0, rng);
        long b10 = ExecutionOutboxRetryPolicy.computeBackoffMs(10, 1000, 60000, 2.0, rng);
        assertThat(b1).isBetween(250L, 1000L);
        assertThat(b10).isBetween(250L, 60000L);

        assertThat(ExecutionOutboxRetryPolicy.isNonRetryable(new SerializationException("bad schema"))).isTrue();
        assertThat(ExecutionOutboxRetryPolicy.isNonRetryable(new IllegalArgumentException("bad type"))).isTrue();
        assertThat(ExecutionOutboxRetryPolicy.isNonRetryable(new TimeoutException("broker timeout"))).isFalse();

        assertThat(ExecutionOutboxRetryPolicy.isBrokerOutageOrTimeout(new TimeoutException("broker timeout"))).isTrue();
        assertThat(ExecutionOutboxRetryPolicy.isBrokerOutageOrTimeout(new SerializationException("bad"))).isFalse();
    }

    @Test
    void tracePropagator_preservesStoredValidTraceparentAndStripsMalformedThroughInterceptor() {
        String storedTraceId = "0123456789abcdef0123456789abcdef";
        String storedSpanId = "1111222233334444";
        String storedTraceparent = "00-" + storedTraceId + "-" + storedSpanId + "-01";

        SpanContext relaySpanCtx = SpanContext.create(
                "fedcba9876543210fedcba9876543210",
                "9999888877776666",
                TraceFlags.getSampled(),
                TraceState.getDefault()
        );
        Context relayContext = Context.root().with(Span.wrap(relaySpanCtx));

        // 1. Valid stored traceparent must be preserved even when relay has an active OTel span
        RecordHeaders validHeaders = new RecordHeaders();
        validHeaders.add(ExecutionKafkaTracePropagator.HEADER_TRACEPARENT,
                storedTraceparent.getBytes(StandardCharsets.UTF_8));
        ExecutionKafkaTracePropagator.inject(validHeaders, relayContext);
        assertThat(ExecutionKafkaTracePropagator.getHeader(validHeaders, ExecutionKafkaTracePropagator.HEADER_TRACEPARENT))
                .isEqualTo(storedTraceparent);

        // 2. Malformed traceparent must be stripped and replaced with active span context
        RecordHeaders malformedHeaders = new RecordHeaders();
        malformedHeaders.add(ExecutionKafkaTracePropagator.HEADER_TRACEPARENT,
                "not-a-valid-traceparent".getBytes(StandardCharsets.UTF_8));
        ExecutionKafkaTracePropagator.inject(malformedHeaders, relayContext);
        assertThat(ExecutionKafkaTracePropagator.getHeader(malformedHeaders, ExecutionKafkaTracePropagator.HEADER_TRACEPARENT))
                .isEqualTo("00-fedcba9876543210fedcba9876543210-9999888877776666-01");

        // 3. Full ProducerInterceptor path preserves stored traceparent + X-Correlation-ID
        ExecutionObservabilityKafkaConfig.TraceContextProducerInterceptor<String, Object> interceptor =
                new ExecutionObservabilityKafkaConfig.TraceContextProducerInterceptor<>();
        ProducerRecord<String, Object> rec = new ProducerRecord<>("task-completed", "10", "payload");
        rec.headers().add(ExecutionKafkaTracePropagator.HEADER_TRACEPARENT,
                storedTraceparent.getBytes(StandardCharsets.UTF_8));
        rec.headers().add(ExecutionKafkaTracePropagator.HEADER_CORRELATION_ID,
                "corr-original".getBytes(StandardCharsets.UTF_8));

        MDC.put(ExecutionKafkaTracePropagator.MDC_CORRELATION_ID, "corr-relay-thread");
        try (var scope = relayContext.makeCurrent()) {
            interceptor.onSend(rec);
        } finally {
            MDC.clear();
        }
        assertThat(ExecutionKafkaTracePropagator.getHeader(rec.headers(), ExecutionKafkaTracePropagator.HEADER_TRACEPARENT))
                .isEqualTo(storedTraceparent);
        assertThat(ExecutionKafkaTracePropagator.getHeader(rec.headers(), ExecutionKafkaTracePropagator.HEADER_CORRELATION_ID))
                .isEqualTo("corr-original");
    }

    @Test
    void relay_publishesAllFourExecutionEventTypesPreservingTraceHeaders() throws Exception {
        String validTp = "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01";
        String headersJson = objectMapper.writeValueAsString(Map.of(
                ExecutionKafkaTracePropagator.HEADER_TRACEPARENT, validTp,
                ExecutionKafkaTracePropagator.HEADER_CORRELATION_ID, "corr-123"
        ));

        List<ExecutionOutboxEvent> rows = List.of(
                row(1L, "ev-1", "101", 1L, "TaskStartedEvent", "task-started",
                        objectMapper.writeValueAsString(TaskStartedEvent.builder().workflowId(101L).taskKey("t1").eventId("ev-1").build()),
                        headersJson),
                row(2L, "ev-2", "101", 2L, "TaskCompletedEvent", "task-completed",
                        objectMapper.writeValueAsString(TaskCompletedEvent.builder().workflowId(101L).taskKey("t1").success(true).eventId("ev-2").build()),
                        headersJson),
                row(3L, "ev-3", "101", 3L, "WorkflowCompletedEvent", "workflow-completed",
                        objectMapper.writeValueAsString(WorkflowCompletedEvent.builder().workflowId(101L).success(true).eventId("ev-3").build()),
                        headersJson),
                row(4L, "ev-4", "101", 4L, "WorkflowExecutionPausedEvent", "workflow-execution-paused",
                        objectMapper.writeValueAsString(WorkflowExecutionPausedEvent.builder().workflowId(101L).lastCompletedExecutionOrder(1).eventId("ev-4").build()),
                        headersJson)
        );

        when(outboxStore.claimNextBatch(anyString(), eq(10), eq(60L), eq(now))).thenReturn(rows);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(outboxStore.markPublishedFenced(anyLong(), anyString(), eq(now))).thenReturn(true);

        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, properties, objectMapper, metrics, fixedClock, "exec-relay-1");

        int published = relay.pollAndDispatch();
        assertThat(published).isEqualTo(4);

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(4)).send(captor.capture());

        List<ProducerRecord<String, Object>> sent = captor.getAllValues();
        assertThat(sent.get(0).value()).isInstanceOf(TaskStartedEvent.class);
        assertThat(sent.get(1).value()).isInstanceOf(TaskCompletedEvent.class);
        assertThat(sent.get(2).value()).isInstanceOf(WorkflowCompletedEvent.class);
        assertThat(sent.get(3).value()).isInstanceOf(WorkflowExecutionPausedEvent.class);
        assertThat(ExecutionKafkaTracePropagator.getHeader(sent.get(0).headers(), ExecutionKafkaTracePropagator.HEADER_TRACEPARENT))
                .isEqualTo(validTp);
        assertThat(meterRegistry.get("orynx.outbox.published.total").tag("service", "execution-service").tag("topic", "task-completed").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void relay_abortsBatchAndReleasesUnprocessedOnBrokerTimeout() throws Exception {
        ExecutionOutboxEvent r1 = row(1L, "ev-1", "10", 1L, "TaskCompletedEvent", "task-completed",
                objectMapper.writeValueAsString(TaskCompletedEvent.builder().workflowId(10L).taskKey("t1").eventId("ev-1").build()), null);
        ExecutionOutboxEvent r2 = row(2L, "ev-2", "20", 1L, "TaskCompletedEvent", "task-completed",
                objectMapper.writeValueAsString(TaskCompletedEvent.builder().workflowId(20L).taskKey("t1").eventId("ev-2").build()), null);

        when(outboxStore.claimNextBatch(anyString(), eq(10), eq(60L), eq(now))).thenReturn(List.of(r1, r2));
        CompletableFuture<SendResult<String, Object>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new TimeoutException("broker down"));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failed);
        when(outboxStore.markRetryWaitFenced(eq(1L), anyString(), eq(1), any(), anyString(), eq(now))).thenReturn(true);
        when(outboxStore.releaseUnprocessedFenced(eq(List.of(2L)), anyString(), eq(now))).thenReturn(1);

        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, properties, objectMapper, metrics, fixedClock, "exec-relay-1");

        ExecutionOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10, "exec-relay-1:tok1");
        assertThat(outcome.abortedOnBrokerOutage()).isTrue();
        assertThat(outcome.publishedCount()).isZero();
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(outboxStore).releaseUnprocessedFenced(eq(List.of(2L)), eq("exec-relay-1:tok1"), eq(now));
        assertThat(meterRegistry.get("orynx.outbox.batch_released.total").tag("service", "execution-service").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void relay_deadLettersNonRetryableImmediatelyAndRespectsPreSendLeaseGuard() throws Exception {
        // Row 1: unsupported eventType -> immediate DEAD_LETTERED
        ExecutionOutboxEvent poison = row(1L, "ev-poison", "10", 1L, "UnknownEvent", "task-completed", "{}", null);
        // Row 2: lease already within 5s safety margin -> skipped by pre-send guard
        ExecutionOutboxEvent nearExpiry = row(2L, "ev-exp", "20", 1L, "TaskStartedEvent", "task-started",
                objectMapper.writeValueAsString(TaskStartedEvent.builder().workflowId(20L).taskKey("t1").eventId("ev-exp").build()), null);
        nearExpiry.setLockedUntil(now.plusSeconds(3));

        when(outboxStore.claimNextBatch(eq("exec-relay-1:tok2"), eq(10), eq(60L), eq(now)))
                .thenReturn(List.of(poison, nearExpiry));
        when(outboxStore.markDeadLetteredFenced(eq(1L), eq("exec-relay-1:tok2"), eq(1), anyString(), eq(now)))
                .thenReturn(true);

        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, properties, objectMapper, metrics, fixedClock, "exec-relay-1");

        ExecutionOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10, "exec-relay-1:tok2");
        assertThat(outcome.publishedCount()).isZero();
        verify(outboxStore).markDeadLetteredFenced(eq(1L), eq("exec-relay-1:tok2"), eq(1), contains("Unsupported execution outbox eventType"), eq(now));
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
    }

    @Test
    void relay_pollLockPreventsOverlappingTicksOnSameInstance() throws Exception {
        CountDownLatch insideClaim = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicInteger claimCalls = new AtomicInteger(0);

        when(outboxStore.claimNextBatch(anyString(), anyInt(), anyLong(), any())).thenAnswer(inv -> {
            claimCalls.incrementAndGet();
            insideClaim.countDown();
            allowFinish.await(5, TimeUnit.SECONDS);
            return List.of();
        });

        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, properties, objectMapper, metrics, fixedClock, "exec-relay-lock");

        Thread t1 = new Thread(relay::pollAndDispatch);
        t1.start();
        assertThat(insideClaim.await(5, TimeUnit.SECONDS)).isTrue();

        // Overlapping call returns immediately without calling claimNextBatch
        assertThat(relay.pollAndDispatch()).isZero();
        assertThat(claimCalls.get()).isEqualTo(1);

        allowFinish.countDown();
        t1.join(5000);
    }

    @Test
    void metrics_registersOldestPendingAgeGaugeWithExecutionServiceTag() {
        ExecutionOutboxRepository repo = mock(ExecutionOutboxRepository.class);
        when(repo.countByStatusIn(anyList())).thenReturn(3L);
        when(repo.findOldestCreatedAtByStatusIn(anyList())).thenReturn(Instant.now().minusSeconds(42));

        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        new ExecutionOutboxMetrics(reg, repo);

        double age = reg.get("orynx.outbox.oldest_pending.age.seconds")
                .tag("service", "execution-service")
                .gauge()
                .value();
        assertThat(age).isGreaterThanOrEqualTo(40.0);

        when(repo.findOldestCreatedAtByStatusIn(anyList())).thenReturn(null);
        double emptyAge = reg.get("orynx.outbox.oldest_pending.age.seconds")
                .tag("service", "execution-service")
                .gauge()
                .value();
        assertThat(emptyAge).isZero();
    }

    private ExecutionOutboxEvent row(
            long id, String eventId, String aggId, long seq, String eventType, String topic,
            String payloadJson, String headersJson
    ) {
        return ExecutionOutboxEvent.builder()
                .id(id)
                .eventId(eventId)
                .aggregateType(ExecutionOutboxSpec.AGGREGATE_TYPE_WORKFLOW_EXECUTION)
                .aggregateId(aggId)
                .aggregateSequence(seq)
                .eventType(eventType)
                .topic(topic)
                .partitionKey(aggId)
                .payloadJson(payloadJson)
                .headersJson(headersJson)
                .status(ExecutionOutboxStatus.CLAIMED)
                .attemptCount(0)
                .maxAttempts(10)
                .nextAttemptAt(now)
                .lockedBy("exec-relay-1:tok")
                .lockedUntil(now.plusSeconds(60))
                .createdAt(now.minusMillis(50))
                .updatedAt(now)
                .build();
    }
}
