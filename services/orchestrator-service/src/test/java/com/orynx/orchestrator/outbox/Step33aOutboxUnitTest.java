package com.orynx.orchestrator.outbox;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.observability.KafkaTraceContextPropagator;
import com.orynx.orchestrator.common.observability.ObservabilityKafkaConfig;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Step33aOutboxUnitTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void retryPolicyComputesBoundedJitteredBackoffAndClassifiesErrors() {
        Random rng = new Random(42L);
        long attempt1 = OutboxRetryPolicy.computeBackoffMs(1, 1000L, 60000L, 2.0, rng);
        long attempt5 = OutboxRetryPolicy.computeBackoffMs(5, 1000L, 60000L, 2.0, rng);
        long attempt20 = OutboxRetryPolicy.computeBackoffMs(20, 1000L, 60000L, 2.0, rng);

        assertThat(attempt1).isBetween(250L, 1000L);
        assertThat(attempt5).isBetween(250L, 16000L);
        assertThat(attempt20).isBetween(250L, 60000L);

        assertThat(OutboxRetryPolicy.isNonRetryable(new IllegalArgumentException("bad payload"))).isTrue();
        assertThat(OutboxRetryPolicy.isNonRetryable(new JsonParseException(null, "malformed"))).isTrue();
        assertThat(OutboxRetryPolicy.isNonRetryable(new TimeoutException("broker timeout"))).isFalse();

        assertThat(OutboxRetryPolicy.isBrokerOutageOrTimeout(new TimeoutException("broker timeout"))).isTrue();
        assertThat(OutboxRetryPolicy.isBrokerOutageOrTimeout(new IllegalArgumentException("bad"))).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void relayPreSendLeaseGuardSkipsNearExpiredRowsWithoutPublishing() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        OutboxProperties props = new OutboxProperties();
        props.getRelay().setLeaseSafetyMarginSeconds(5L);

        OrchestratorOutboxEvent nearExpired = OrchestratorOutboxEvent.builder()
                .id(1L)
                .eventId("evt-near-expired")
                .aggregateId("10")
                .eventType("WorkflowPausedEvent")
                .topic("workflow-paused")
                .partitionKey("10")
                .payloadJson("{\"workflowId\":10,\"workflowName\":\"wf\",\"eventId\":\"evt-near-expired\",\"generation\":1}")
                .status(OutboxEventStatus.CLAIMED)
                .lockedBy("relay-1:tok1")
                .lockedUntil(now.plusSeconds(3))
                .createdAt(now.minusSeconds(10))
                .build();

        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any()))
                .thenReturn(List.of(nearExpired));

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(new SimpleMeterRegistry(), null),
                fixedClock, "relay-1");

        OrchestratorOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10);

        assertThat(outcome.claimedCount()).isEqualTo(1);
        assertThat(outcome.publishedCount()).isZero();
        verifyNoInteractions(kafkaTemplate);
        verify(store, never()).markPublishedFenced(anyLong(), anyString(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void relayFailFastReleasesUnprocessedRowsOnBrokerTimeoutWithoutIncrementingAttempts() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent row1 = sampleClaimedEvent(101L, "evt-1", "1", now);
        OrchestratorOutboxEvent row2 = sampleClaimedEvent(102L, "evt-2", "2", now);
        OrchestratorOutboxEvent row3 = sampleClaimedEvent(103L, "evt-3", "3", now);

        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any()))
                .thenReturn(List.of(row1, row2, row3));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("Kafka broker unreachable")));
        when(store.markRetryWaitFenced(eq(101L), startsWith("relay-1:"), eq(1), any(), anyString(), any()))
                .thenReturn(true);
        when(store.releaseUnprocessedFenced(eq(List.of(102L, 103L)), startsWith("relay-1:"), any()))
                .thenReturn(2);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(registry, null),
                fixedClock, "relay-1");

        OrchestratorOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10);

        assertThat(outcome.abortedOnBrokerOutage()).isTrue();
        assertThat(outcome.publishedCount()).isZero();
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(store).markRetryWaitFenced(eq(101L), startsWith("relay-1:"), eq(1), any(), anyString(), any());
        verify(store).releaseUnprocessedFenced(eq(List.of(102L, 103L)), startsWith("relay-1:"), any());
        assertThat(registry.counter("orynx.outbox.batch_released.total", "service", "orchestrator-service").count())
                .isEqualTo(2.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void relayTransitionsNonRetryableErrorDirectlyToDeadLetteredAndRedactsError() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent badRow = OrchestratorOutboxEvent.builder()
                .id(201L)
                .eventId("evt-bad")
                .aggregateId("5")
                .eventType("UnsupportedEventType")
                .topic("workflow-paused")
                .partitionKey("5")
                .payloadJson("{}")
                .status(OutboxEventStatus.CLAIMED)
                .attemptCount(0)
                .maxAttempts(10)
                .lockedBy("relay-1:tok")
                .lockedUntil(now.plusSeconds(60))
                .createdAt(now)
                .build();

        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any())).thenReturn(List.of(badRow));
        when(store.markDeadLetteredFenced(eq(201L), startsWith("relay-1:"), eq(1), anyString(), any())).thenReturn(true);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(registry, null),
                fixedClock, "relay-1");

        relay.processSingleBatch(10);

        verify(store).markDeadLetteredFenced(eq(201L), startsWith("relay-1:"), eq(1), contains("Unsupported outbox eventType"), any());
        assertThat(registry.counter("orynx.outbox.dead_letter.total",
                "service", "orchestrator-service", "topic", "workflow-paused").count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void relayRecordsFencedFinalizeWhenLeaseWasReclaimedMidSend() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent row = sampleClaimedEvent(301L, "evt-fenced", "9", now);
        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any())).thenReturn(List.of(row));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(store.markPublishedFenced(eq(301L), startsWith("relay-1:"), any())).thenReturn(false);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(registry, null),
                fixedClock, "relay-1");

        OrchestratorOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10);

        assertThat(outcome.publishedCount()).isZero();
        assertThat(registry.counter("orynx.outbox.fenced_finalize.total",
                "service", "orchestrator-service", "topic", "workflow-paused").count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void storedTraceparentSurvivesTraceContextProducerInterceptorEvenWithActiveRelaySpan() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        String originalTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String relayTraceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String relaySpanId = "bbbbbbbbbbbbbbbb";

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent row = sampleClaimedEvent(401L, "evt-hdr", "12", now);
        row.setHeadersJson("{\"traceparent\":\"" + originalTraceparent
                + "\",\"X-Correlation-ID\":\"corr-123\",\"X-Event-ID\":\"evt-hdr\"}");

        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any())).thenReturn(List.of(row));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(store.markPublishedFenced(eq(401L), startsWith("relay-1:"), any())).thenReturn(true);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, null, fixedClock, "relay-1");
        relay.processSingleBatch(10);

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, Object> sent = captor.getValue();

        // Execute the real TraceContextProducerInterceptor under an unrelated active relay span
        SpanContext relaySpanCtx = SpanContext.create(
                relayTraceId, relaySpanId, TraceFlags.getSampled(), TraceState.getDefault());
        Context relayContext = Context.root().with(Span.wrap(relaySpanCtx));
        ObservabilityKafkaConfig.TraceContextProducerInterceptor<String, Object> interceptor =
                new ObservabilityKafkaConfig.TraceContextProducerInterceptor<>();

        try (Scope ignored = relayContext.makeCurrent()) {
            interceptor.onSend(sent);
        }

        // Valid stored business traceparent MUST survive and NOT be overwritten by relay span
        assertThat(sent.headers().headers(KafkaTraceContextPropagator.HEADER_TRACEPARENT)).hasSize(1);
        assertThat(new String(sent.headers().lastHeader(KafkaTraceContextPropagator.HEADER_TRACEPARENT).value()))
                .isEqualTo(originalTraceparent);
        assertThat(new String(sent.headers().lastHeader("X-Correlation-ID").value())).isEqualTo("corr-123");
        assertThat(new String(sent.headers().lastHeader("X-Event-ID").value())).isEqualTo("evt-hdr");
        assertThat(sent.value()).isInstanceOf(WorkflowPausedEvent.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void malformedOrMissingTraceparentIsSafelyHandledByRelayAndInterceptor() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        String fallbackTraceId = "11111111111111111111111111111111";
        String fallbackSpanId = "2222222222222222";

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent malformedRow = sampleClaimedEvent(402L, "evt-bad-tp", "12", now);
        malformedRow.setHeadersJson("{\"traceparent\":\"not-a-valid-traceparent\",\"X-Correlation-ID\":\"corr-bad\"}");

        OrchestratorOutboxEvent missingRow = sampleClaimedEvent(403L, "evt-no-tp", "13", now);
        missingRow.setHeadersJson("{\"X-Correlation-ID\":\"corr-none\"}");

        when(store.claimNextBatch(startsWith("relay-1:"), anyInt(), anyLong(), any()))
                .thenReturn(List.of(malformedRow, missingRow));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(store.markPublishedFenced(anyLong(), startsWith("relay-1:"), any())).thenReturn(true);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, null, fixedClock, "relay-1");
        relay.processSingleBatch(10);

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(2)).send(captor.capture());

        SpanContext fallbackCtx = SpanContext.create(
                fallbackTraceId, fallbackSpanId, TraceFlags.getSampled(), TraceState.getDefault());
        ObservabilityKafkaConfig.TraceContextProducerInterceptor<String, Object> interceptor =
                new ObservabilityKafkaConfig.TraceContextProducerInterceptor<>();

        for (ProducerRecord<String, Object> rec : captor.getAllValues()) {
            // Malformed traceparent was already stripped by attachStoredHeaders
            assertThat(rec.headers().lastHeader(KafkaTraceContextPropagator.HEADER_TRACEPARENT)).isNull();
            try (Scope ignored = Context.root().with(Span.wrap(fallbackCtx)).makeCurrent()) {
                interceptor.onSend(rec);
            }
            assertThat(rec.headers().headers(KafkaTraceContextPropagator.HEADER_TRACEPARENT)).hasSize(1);
            assertThat(new String(rec.headers().lastHeader(KafkaTraceContextPropagator.HEADER_TRACEPARENT).value()))
                    .isEqualTo("00-" + fallbackTraceId + "-" + fallbackSpanId + "-01");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void overlappingPollIsSkippedNonBlockinglyAndEachBatchUsesUniqueClaimToken() throws Exception {
        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        OutboxProperties props = new OutboxProperties();
        props.getRelay().setBatchSize(10);

        CountDownLatch insideClaim = new CountDownLatch(1);
        CountDownLatch releaseClaim = new CountDownLatch(1);
        List<String> observedTokens = new CopyOnWriteArrayList<>();

        when(store.claimNextBatch(anyString(), anyInt(), anyLong(), any())).thenAnswer(inv -> {
            observedTokens.add(inv.getArgument(0));
            if (observedTokens.size() == 1) {
                insideClaim.countDown();
                releaseClaim.await(5, TimeUnit.SECONDS);
            }
            return List.of();
        });

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, null, Clock.systemUTC(), "relay-jvm");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> firstPoll = pool.submit(relay::pollAndDispatch);
            assertThat(insideClaim.await(5, TimeUnit.SECONDS)).isTrue();

            // Overlapping poll on the same JVM MUST skip immediately without calling claimNextBatch
            int skippedResult = relay.pollAndDispatch();
            assertThat(skippedResult).isZero();
            assertThat(observedTokens).hasSize(1);

            releaseClaim.countDown();
            firstPoll.get(5, TimeUnit.SECONDS);

            // Subsequent sequential poll MUST use a distinct per-batch claim token
            relay.pollAndDispatch();
            assertThat(observedTokens).hasSize(2);
            assertThat(observedTokens.get(0)).startsWith("relay-jvm:");
            assertThat(observedTokens.get(1)).startsWith("relay-jvm:");
            assertThat(observedTokens.get(0)).isNotEqualTo(observedTokens.get(1));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void oldestPendingAgeGaugeReportsZeroWhenEmptyAndPositiveWhenRowsExist() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OrchestratorOutboxRepository repo = mock(OrchestratorOutboxRepository.class);
        when(repo.findOldestCreatedAtByStatusIn(anyList())).thenReturn(null);

        new OutboxMetrics(registry, repo);

        assertThat(registry.get("orynx.outbox.oldest_pending.age.seconds")
                .tag("service", "orchestrator-service")
                .gauge().value()).isEqualTo(0.0);

        when(repo.findOldestCreatedAtByStatusIn(anyList())).thenReturn(Instant.now().minusSeconds(45));
        assertThat(registry.get("orynx.outbox.oldest_pending.age.seconds")
                .tag("service", "orchestrator-service")
                .gauge().value()).isGreaterThanOrEqualTo(40.0);
    }

    @Test
    void replayServiceRejectsNonDeadLetteredEventsAndBlankReason() {
        OrchestratorOutboxRepository repo = mock(OrchestratorOutboxRepository.class);
        OrchestratorOutboxReplayAuditRepository auditRepo = mock(OrchestratorOutboxReplayAuditRepository.class);
        OutboxReplayService service = new OutboxReplayService(repo, auditRepo, null, null, Clock.systemUTC());

        assertThatThrownBy(() -> service.replayDeadLetteredEvent("evt-1", "op", "   "))
                .isInstanceOf(IllegalArgumentException.class);

        OrchestratorOutboxEvent pending = OrchestratorOutboxEvent.builder()
                .id(1L).eventId("evt-1").status(OutboxEventStatus.PENDING).build();
        when(repo.findByEventIdForUpdate("evt-1")).thenReturn(java.util.Optional.of(pending));

        assertThatThrownBy(() -> service.replayDeadLetteredEvent("evt-1", "operator", "manual retry"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Only DEAD_LETTERED");
    }

    private OrchestratorOutboxEvent sampleClaimedEvent(long id, String eventId, String wfId, Instant now) {
        return OrchestratorOutboxEvent.builder()
                .id(id)
                .eventId(eventId)
                .aggregateType("WORKFLOW")
                .aggregateId(wfId)
                .eventType("WorkflowPausedEvent")
                .topic("workflow-paused")
                .partitionKey(wfId)
                .payloadJson("{\"workflowId\":" + wfId + ",\"workflowName\":\"wf\",\"eventId\":\"" + eventId + "\",\"generation\":1}")
                .status(OutboxEventStatus.CLAIMED)
                .attemptCount(0)
                .maxAttempts(10)
                .lockedBy("relay-1:tok")
                .lockedUntil(now.plusSeconds(60))
                .createdAt(now.minusSeconds(2))
                .build();
    }
}
