package com.orynx.orchestrator.outbox;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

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
                .lockedBy("relay-1")
                .lockedUntil(now.plusSeconds(3)) // within 5s safety margin!
                .createdAt(now.minusSeconds(10))
                .build();

        when(store.claimNextBatch(eq("relay-1"), anyInt(), anyLong(), any()))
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

        when(store.claimNextBatch(eq("relay-1"), anyInt(), anyLong(), any()))
                .thenReturn(List.of(row1, row2, row3));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("Kafka broker unreachable")));
        when(store.markRetryWaitFenced(eq(101L), eq("relay-1"), eq(1), any(), anyString(), any()))
                .thenReturn(true);
        when(store.releaseUnprocessedFenced(eq(List.of(102L, 103L)), eq("relay-1"), any()))
                .thenReturn(2);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(registry, null),
                fixedClock, "relay-1");

        OrchestratorOutboxRelay.BatchOutcome outcome = relay.processSingleBatch(10);

        assertThat(outcome.abortedOnBrokerOutage()).isTrue();
        assertThat(outcome.publishedCount()).isZero();
        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(store).markRetryWaitFenced(eq(101L), eq("relay-1"), eq(1), any(), anyString(), any());
        verify(store).releaseUnprocessedFenced(eq(List.of(102L, 103L)), eq("relay-1"), any());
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
                .lockedBy("relay-1")
                .lockedUntil(now.plusSeconds(60))
                .createdAt(now)
                .build();

        when(store.claimNextBatch(eq("relay-1"), anyInt(), anyLong(), any())).thenReturn(List.of(badRow));
        when(store.markDeadLetteredFenced(eq(201L), eq("relay-1"), eq(1), anyString(), any())).thenReturn(true);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, new OutboxMetrics(registry, null),
                fixedClock, "relay-1");

        relay.processSingleBatch(10);

        verify(store).markDeadLetteredFenced(eq(201L), eq("relay-1"), eq(1), contains("Unsupported outbox eventType"), any());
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
        when(store.claimNextBatch(eq("relay-1"), anyInt(), anyLong(), any())).thenReturn(List.of(row));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(store.markPublishedFenced(eq(301L), eq("relay-1"), any())).thenReturn(false);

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
    void relayRestoresStoredTraceAndCorrelationHeadersOnKafkaRecord() {
        Instant now = Instant.parse("2026-11-28T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        OrchestratorOutboxStore store = mock(OrchestratorOutboxStore.class);
        KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);
        OutboxProperties props = new OutboxProperties();

        OrchestratorOutboxEvent row = sampleClaimedEvent(401L, "evt-hdr", "12", now);
        row.setHeadersJson("{\"traceparent\":\"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01\",\"X-Correlation-ID\":\"corr-123\"}");

        when(store.claimNextBatch(eq("relay-1"), anyInt(), anyLong(), any())).thenReturn(List.of(row));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        when(store.markPublishedFenced(eq(401L), eq("relay-1"), any())).thenReturn(true);

        OrchestratorOutboxRelay relay = new OrchestratorOutboxRelay(
                store, kafkaTemplate, props, objectMapper, null, fixedClock, "relay-1");

        relay.processSingleBatch(10);

        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, Object> sent = captor.getValue();
        assertThat(sent.topic()).isEqualTo("workflow-paused");
        assertThat(sent.key()).isEqualTo("12");
        assertThat(sent.value()).isInstanceOf(WorkflowPausedEvent.class);
        assertThat(new String(sent.headers().lastHeader("traceparent").value()))
                .isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        assertThat(new String(sent.headers().lastHeader("X-Correlation-ID").value()))
                .isEqualTo("corr-123");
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
                .lockedBy("relay-1")
                .lockedUntil(now.plusSeconds(60))
                .createdAt(now.minusSeconds(2))
                .build();
    }
}
