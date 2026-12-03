package com.orynx.orchestrator.agent;

import com.orynx.orchestrator.common.config.KafkaReliabilityConfig;
import com.orynx.orchestrator.common.observability.KafkaTraceContextPropagator;
import com.orynx.orchestrator.common.observability.ObservabilityKafkaConfig;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.event.ExecutionEvent;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.messaging.converter.MessageConversionException;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Step 71: Focused unit tests for {@link AgentMessageEventConsumer} validation, tenant ownership
 * enforcement, idempotency, trace/correlation propagation, and {@code agent-messages.DLT} recovery.
 */
class Step71AgentMessageTimelineConsumerUnitTest {

    private WorkflowRepository workflowRepository;
    private WorkflowExecutionRepository workflowExecutionRepository;
    private ExecutionEventRepository executionEventRepository;
    private WorkflowEventRecorder workflowEventRecorder;
    private AgentMessageEventConsumer consumer;

    @BeforeEach
    void setUp() {
        workflowRepository = mock(WorkflowRepository.class);
        workflowExecutionRepository = mock(WorkflowExecutionRepository.class);
        executionEventRepository = mock(ExecutionEventRepository.class);
        workflowEventRecorder = new WorkflowEventRecorder(executionEventRepository, null, null, null);
        consumer = new AgentMessageEventConsumer(
                workflowRepository,
                workflowExecutionRepository,
                workflowEventRecorder
        );
    }

    private AgentMessageEvent validEvent() {
        return AgentMessageEvent.builder()
                .eventId("evt-uuid-1")
                .userId(10L)
                .workflowId(42L)
                .executionId(100L)
                .generation(1L)
                .fromAgentKey("researcher-1")
                .toAgentKey("reviewer-1")
                .sourceTaskKey("step1")
                .targetTaskKey("step2")
                .messageType("HANDOFF")
                .payloadJson("{\"summary\":\"ready\"}")
                .correlationId("corr-step71-abc")
                .idempotencyKey("exec:100:gen:1:from:step1:to:step2")
                .timestamp(1_700_000_000_000L)
                .build();
    }

    @Test
    void validEventPersistsCorrelatedSanitizedTimelineEventAndDeduplicatesRedelivery() {
        AgentMessageEvent event = validEvent();
        when(workflowRepository.findByIdAndUserId(42L, 10L))
                .thenReturn(Optional.of(Workflow.builder().id(42L).userId(10L).build()));
        when(workflowExecutionRepository.findByIdAndWorkflowId(100L, 42L))
                .thenReturn(Optional.of(WorkflowExecution.builder().id(100L).build()));

        String expectedEventId = AgentMessageEventConsumer.buildTimelineEventId(event.getIdempotencyKey());
        when(executionEventRepository.existsByWorkflowIdAndEventId(42L, expectedEventId))
                .thenReturn(false)
                .thenReturn(true);
        when(executionEventRepository.save(any(ExecutionEvent.class)))
                .thenAnswer(inv -> {
                    ExecutionEvent e = inv.getArgument(0);
                    e.setId(701L);
                    return e;
                });

        // First delivery persists
        consumer.consumeAgentMessage(event);
        // Duplicate delivery is suppressed by idempotency key
        consumer.consumeAgentMessage(event);

        ArgumentCaptor<ExecutionEvent> captor = ArgumentCaptor.forClass(ExecutionEvent.class);
        verify(executionEventRepository, times(1)).save(captor.capture());

        ExecutionEvent saved = captor.getValue();
        assertThat(saved.getWorkflowId()).isEqualTo(42L);
        assertThat(saved.getExecutionId()).isEqualTo(100L);
        assertThat(saved.getEventId()).isEqualTo(expectedEventId);
        assertThat(saved.getEventType()).isEqualTo("AGENT_HANDOFF");
        assertThat(saved.getEventCategory()).isEqualTo("EXECUTION");
        assertThat(saved.getActorType()).isEqualTo("AGENT");
        assertThat(saved.getActorId()).isEqualTo("agent:researcher-1");
        assertThat(saved.getPreviousState()).isEqualTo("researcher-1");
        assertThat(saved.getNewState()).isEqualTo("reviewer-1");
        assertThat(saved.getCorrelationId()).isEqualTo("corr-step71-abc");
        assertThat(saved.getCausationId()).isEqualTo("evt-uuid-1");
        assertThat(saved.getMetadataJson())
                .contains("\"fromAgentKey\":\"researcher-1\"")
                .contains("\"toAgentKey\":\"reviewer-1\"")
                .contains("\"sourceTaskKey\":\"step1\"")
                .contains("\"targetTaskKey\":\"step2\"")
                .contains("\"hasPayload\":true")
                .doesNotContain("ready");
    }

    @Test
    void rejectsCrossTenantAndMismatchedExecutionPayloads() {
        AgentMessageEvent event = validEvent();
        when(workflowRepository.findByIdAndUserId(42L, 10L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> consumer.consumeAgentMessage(event))
                .isInstanceOf(MessageConversionException.class)
                .hasMessageContaining("not owned by userId=10");
        verify(executionEventRepository, never()).save(any());

        when(workflowRepository.findByIdAndUserId(42L, 10L))
                .thenReturn(Optional.of(Workflow.builder().id(42L).userId(10L).build()));
        when(workflowExecutionRepository.findByIdAndWorkflowId(100L, 42L))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> consumer.consumeAgentMessage(event))
                .isInstanceOf(MessageConversionException.class)
                .hasMessageContaining("does not belong to workflowId=42");
        verify(executionEventRepository, never()).save(any());
    }

    @Test
    void rejectsMalformedPayloadsWithNonRetryableException() {
        assertThatThrownBy(() -> consumer.consumeAgentMessage(null))
                .isInstanceOf(MessageConversionException.class);

        AgentMessageEvent missingIdempotency = validEvent();
        missingIdempotency.setIdempotencyKey("   ");
        assertThatThrownBy(() -> consumer.consumeAgentMessage(missingIdempotency))
                .isInstanceOf(MessageConversionException.class);

        AgentMessageEvent missingAgents = validEvent();
        missingAgents.setToAgentKey("");
        assertThatThrownBy(() -> consumer.consumeAgentMessage(missingAgents))
                .isInstanceOf(MessageConversionException.class);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void poisonAgentMessageRoutesDirectlyToAgentMessagesDlt() {
        KafkaTemplate<String, Object> dltTemplate = mock(KafkaTemplate.class);
        when(dltTemplate.send(eq("agent-messages.DLT"), eq("100"), any(Map.class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        ObjectProvider<KafkaTemplate<?, ?>> provider = mock(ObjectProvider.class);
        doReturn(dltTemplate).when(provider).getIfAvailable();

        KafkaReliabilityConfig reliabilityConfig = new KafkaReliabilityConfig(provider);
        CommonErrorHandler errorHandler = reliabilityConfig.kafkaCommonErrorHandler(10L, 3L);

        ConsumerRecord<Object, Object> poisonRecord = new ConsumerRecord<>(
                AgentMessageEvent.TOPIC, 0, 12L, "100", "{\"bad\":\"payload\"}"
        );
        MessageConversionException poisonEx = new MessageConversionException("AgentMessageEvent requires a positive workflowId");

        errorHandler.handleOne(
                poisonEx,
                poisonRecord,
                mock(Consumer.class),
                mock(MessageListenerContainer.class)
        );

        ArgumentCaptor<Map<String, Object>> dltPayloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(dltTemplate, times(1)).send(eq("agent-messages.DLT"), eq("100"), dltPayloadCaptor.capture());
        assertThat(dltPayloadCaptor.getValue().get("originalTopic")).isEqualTo(AgentMessageEvent.TOPIC);
        assertThat(dltPayloadCaptor.getValue().get("key")).isEqualTo("100");
    }

    @Test
    void traceContextInterceptorPropagatesCorrelationHeaderIntoTimelineEvent() {
        AgentMessageEvent event = validEvent();
        event.setCorrelationId(null); // Force resolution from Kafka header / MDC

        when(workflowRepository.findByIdAndUserId(42L, 10L))
                .thenReturn(Optional.of(Workflow.builder().id(42L).userId(10L).build()));
        when(workflowExecutionRepository.findByIdAndWorkflowId(100L, 42L))
                .thenReturn(Optional.of(WorkflowExecution.builder().id(100L).build()));
        when(executionEventRepository.existsByWorkflowIdAndEventId(any(), any())).thenReturn(false);
        when(executionEventRepository.save(any(ExecutionEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        ConsumerRecord<String, AgentMessageEvent> record = new ConsumerRecord<>(
                AgentMessageEvent.TOPIC, 0, 1L, "100", event
        );
        record.headers().add(new RecordHeader(
                KafkaTraceContextPropagator.HEADER_CORRELATION_ID,
                "hdr-corr-71".getBytes(StandardCharsets.UTF_8)
        ));
        record.headers().add(new RecordHeader(
                KafkaTraceContextPropagator.HEADER_TRACEPARENT,
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01".getBytes(StandardCharsets.UTF_8)
        ));

        ObservabilityKafkaConfig.TraceContextRecordInterceptor<String, AgentMessageEvent> interceptor =
                new ObservabilityKafkaConfig.TraceContextRecordInterceptor<>();
        try {
            interceptor.intercept(record, null);
            consumer.consumeAgentMessage(record.value());
        } finally {
            interceptor.afterRecord(record, null);
        }

        ArgumentCaptor<ExecutionEvent> captor = ArgumentCaptor.forClass(ExecutionEvent.class);
        verify(executionEventRepository).save(captor.capture());
        assertThat(captor.getValue().getCorrelationId()).isEqualTo("hdr-corr-71");
        assertThat(captor.getValue().getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @Test
    void longIdempotencyKeysHashWithoutPrefixCollision() {
        String prefix = "x".repeat(260);
        String idA = AgentMessageEventConsumer.buildTimelineEventId(prefix + "-A");
        String idB = AgentMessageEventConsumer.buildTimelineEventId(prefix + "-B");
        assertThat(idA).hasSizeLessThanOrEqualTo(255);
        assertThat(idB).hasSizeLessThanOrEqualTo(255);
        assertThat(idA).isNotEqualTo(idB);
    }
}
