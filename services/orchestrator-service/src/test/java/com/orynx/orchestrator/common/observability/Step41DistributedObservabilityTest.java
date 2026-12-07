package com.orynx.orchestrator.common.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.config.AsyncConfig;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.observability.dto.ObservabilityOverviewResponse;
import com.orynx.orchestrator.common.observability.dto.TraceCorrelationResponse;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.ExecutionEvent;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class Step41DistributedObservabilityTest {

    private static final String VALID_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String VALID_SPAN_ID = "00f067aa0ba902b7";

    @Mock
    private WorkflowRepository workflowRepository;

    @Mock
    private ExecutionEventRepository executionEventRepository;

    @AfterEach
    void tearDown() {
        MDC.clear();
        UserContext.clear();
    }

    @Test
    void traceContextSupportParsesValidW3cTraceparentAndRejectsInvalidOrZeroIds() {
        TraceContextSupport.ParsedTraceparent parsed =
                TraceContextSupport.parseTraceparent("00-" + VALID_TRACE_ID + "-" + VALID_SPAN_ID + "-01");
        assertThat(parsed).isNotNull();
        assertThat(parsed.traceId()).isEqualTo(VALID_TRACE_ID);
        assertThat(parsed.spanId()).isEqualTo(VALID_SPAN_ID);
        assertThat(parsed.flags()).isEqualTo("01");

        assertThat(TraceContextSupport.parseTraceparent("ff-" + VALID_TRACE_ID + "-" + VALID_SPAN_ID + "-01")).isNull();
        assertThat(TraceContextSupport.parseTraceparent("00-00000000000000000000000000000000-" + VALID_SPAN_ID + "-01")).isNull();
        assertThat(TraceContextSupport.parseTraceparent("00-" + VALID_TRACE_ID + "-0000000000000000-01")).isNull();
        assertThat(TraceContextSupport.parseTraceparent("not-a-traceparent")).isNull();
    }

    @Test
    void asyncTaskDecoratorPropagatesAndCleansUpMdcAcrossWorkerThreads() throws Exception {
        AsyncConfig asyncConfig = new AsyncConfig();
        TaskDecorator decorator = asyncConfig.observabilityTaskDecorator();

        MDC.put(TraceContextSupport.MDC_TRACE_ID, VALID_TRACE_ID);
        MDC.put(TraceContextSupport.MDC_SPAN_ID, VALID_SPAN_ID);
        MDC.put("correlationId", "corr-async-1");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<String> seenTrace = new AtomicReference<>();
            AtomicReference<String> seenSpan = new AtomicReference<>();
            AtomicReference<String> seenCorr = new AtomicReference<>();
            CountDownLatch latch = new CountDownLatch(1);

            Runnable decorated = decorator.decorate(() -> {
                seenTrace.set(MDC.get(TraceContextSupport.MDC_TRACE_ID));
                seenSpan.set(MDC.get(TraceContextSupport.MDC_SPAN_ID));
                seenCorr.set(MDC.get("correlationId"));
                latch.countDown();
            });

            pool.submit(decorated);
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seenTrace.get()).isEqualTo(VALID_TRACE_ID);
            assertThat(seenSpan.get()).isEqualTo(VALID_SPAN_ID);
            assertThat(seenCorr.get()).isEqualTo("corr-async-1");

            // Ensure worker thread MDC was restored/cleared after execution
            String leakedTrace = pool.submit(() -> MDC.get(TraceContextSupport.MDC_TRACE_ID)).get(5, TimeUnit.SECONDS);
            assertThat(leakedTrace).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void workflowEventRecorderCapturesTraceIdAndSpanIdFromMdc() {
        WorkflowEventRecorder recorder = new WorkflowEventRecorder(
                executionEventRepository,
                new ObjectMapper(),
                new SimpleMeterRegistry()
        );
        when(executionEventRepository.existsByWorkflowIdAndEventId(15L, "evt-trace-1")).thenReturn(false);
        when(executionEventRepository.save(any(ExecutionEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        MDC.put(TraceContextSupport.MDC_TRACE_ID, VALID_TRACE_ID);
        MDC.put(TraceContextSupport.MDC_SPAN_ID, VALID_SPAN_ID);

        ExecutionEvent saved = recorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("evt-trace-1")
                .workflowId(15L)
                .eventType("WORKFLOW_STARTED")
                .eventCategory("WORKFLOW")
                .outcome("INFO")
                .build());

        assertThat(saved).isNotNull();
        assertThat(saved.getTraceId()).isEqualTo(VALID_TRACE_ID);
        assertThat(saved.getSpanId()).isEqualTo(VALID_SPAN_ID);
    }

    @Test
    void observabilityServiceEnforcesAuthenticationValidationAndUserScopedTraceAggregation() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ObservabilityService service = new ObservabilityService(
                workflowRepository,
                executionEventRepository,
                meterRegistry,
                "test",
                false,
                "grpc",
                "parentbased_traceidratio"
        );

        assertThatThrownBy(service::getOverview).isInstanceOf(UnauthorizedException.class);

        UserContext.set(42L, "obs@orynx.test");
        assertThatThrownBy(() -> service.getTraceCorrelation("invalid-trace"))
                .isInstanceOf(IllegalArgumentException.class);

        when(workflowRepository.countByUserId(42L)).thenReturn(3L);
        when(workflowRepository.countByUserIdAndStatus(42L, WorkflowStatus.RUNNING)).thenReturn(1L);
        when(workflowRepository.countByUserIdAndStatus(42L, WorkflowStatus.COMPLETED)).thenReturn(1L);
        when(workflowRepository.countByUserIdAndStatus(42L, WorkflowStatus.FAILED)).thenReturn(1L);
        when(executionEventRepository.countByWorkflowUserId(42L)).thenReturn(10L);
        when(executionEventRepository.countTracedByWorkflowUserId(42L)).thenReturn(8L);
        when(executionEventRepository.countFailuresByWorkflowUserId(42L)).thenReturn(2L);

        ObservabilityOverviewResponse overview = service.getOverview();
        assertThat(overview.getTotalWorkflows()).isEqualTo(3L);
        assertThat(overview.getTracedEvents()).isEqualTo(8L);
        assertThat(overview.getServices()).hasSize(7);
        assertThat(overview.getServices())
                .extracting(ObservabilityOverviewResponse.ServiceObservabilityStatus::getName)
                .contains("memory-service", "realtime-service");
        assertThat(overview.getServices())
                .allSatisfy(s -> {
                    assertThat(s.getStatusSource()).isEqualTo("STATIC_INVENTORY");
                    assertThat(s.isLiveHealthChecked()).isFalse();
                });

        ExecutionEvent e1 = ExecutionEvent.builder()
                .id(1L).workflowId(7L).executionId(100L).sourceService("orchestrator-service")
                .eventType("WORKFLOW_STARTED").status("RUNNING").outcome("INFO")
                .traceId(VALID_TRACE_ID).spanId(VALID_SPAN_ID).timestamp(1000L).build();
        ExecutionEvent e2 = ExecutionEvent.builder()
                .id(2L).workflowId(7L).executionId(100L).taskId(22L).sourceService("execution-service")
                .eventType("TASK_FAILED").status("FAILED").outcome("FAILURE").errorCode("HTTP_502")
                .traceId(VALID_TRACE_ID).spanId("1111222233334444").timestamp(1250L).build();

        when(executionEventRepository.findByTraceIdAndUserIdOrderByTimestampAscIdAsc(
                VALID_TRACE_ID, 42L, PageRequest.of(0, 501)))
                .thenReturn(List.of(e1, e2));

        TraceCorrelationResponse trace = service.getTraceCorrelation(VALID_TRACE_ID);
        assertThat(trace.getEventCount()).isEqualTo(2);
        assertThat(trace.isTruncated()).isFalse();
        assertThat(trace.getErrorCount()).isEqualTo(1);
        assertThat(trace.getDurationMs()).isEqualTo(250L);
        assertThat(trace.getServicesInvolved()).containsExactly("orchestrator-service", "execution-service");
        assertThat(trace.getWorkflowIds()).containsExactly(7L);
        assertThat(trace.getTaskIds()).containsExactly(22L);
    }

    @Test
    void realOpenTelemetrySdkPropagatesParentChildSpansAcrossHttpKafkaAndAsync() throws Exception {
        List<SpanData> exported = new ArrayList<>();
        SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(new io.opentelemetry.sdk.trace.export.SpanExporter() {
                    @Override
                    public io.opentelemetry.sdk.common.CompletableResultCode export(java.util.Collection<SpanData> spans) {
                        exported.addAll(spans);
                        return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public io.opentelemetry.sdk.common.CompletableResultCode flush() {
                        return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public io.opentelemetry.sdk.common.CompletableResultCode shutdown() {
                        return io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build();
        Tracer tracer = sdk.getTracer("step41-audit");

        try {
            // 1. Incoming HTTP traceparent extraction -> real child span
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/workflows/7");
            req.addHeader(TraceContextSupport.TRACEPARENT_HEADER, "00-" + VALID_TRACE_ID + "-" + VALID_SPAN_ID + "-01");
            Context httpParentCtx = TraceContextSupport.extractValidHttpContext(req);
            assertThat(httpParentCtx).isNotNull();

            RecordHeaders kafkaHeaders = new RecordHeaders();
            try (Scope ignored = httpParentCtx.makeCurrent()) {
                Span httpChild = tracer.spanBuilder("http-handler").startSpan();
                try (Scope spanScope = httpChild.makeCurrent()) {
                    // 2. Inject active span into Kafka headers
                    KafkaTraceContextPropagator.inject(kafkaHeaders, Context.current());
                } finally {
                    httpChild.end();
                }
            }

            // 3. Extract from Kafka consumer record -> real child consumer span
            ConsumerRecord<String, String> record = new ConsumerRecord<>("workflow-events", 0, 0L, "7", "payload");
            kafkaHeaders.forEach(h -> record.headers().add(h));
            Span consumerSpan = KafkaTraceContextPropagator.startConsumerSpan(
                    tracer,
                    "workflow-events",
                    record.headers(),
                    "orynx-kafka-consume"
            );
            try (Scope consumerScope = consumerSpan.makeCurrent()) {
                // 4. Async TaskDecorator preserves active OpenTelemetry Span across worker thread
                TaskDecorator decorator = new AsyncConfig().observabilityTaskDecorator();
                ExecutorService pool = Executors.newSingleThreadExecutor();
                try {
                    AtomicReference<String> asyncTraceId = new AtomicReference<>();
                    CountDownLatch latch = new CountDownLatch(1);
                    pool.submit(decorator.decorate(() -> {
                        asyncTraceId.set(Span.current().getSpanContext().getTraceId());
                        latch.countDown();
                    }));
                    assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(asyncTraceId.get()).isEqualTo(VALID_TRACE_ID);
                } finally {
                    pool.shutdownNow();
                }
            } finally {
                consumerSpan.end();
            }

            assertThat(exported).hasSize(2);
            assertThat(exported.get(0).getTraceId()).isEqualTo(VALID_TRACE_ID);
            assertThat(exported.get(0).getParentSpanId()).isEqualTo(VALID_SPAN_ID);
            assertThat(exported.get(1).getTraceId()).isEqualTo(VALID_TRACE_ID);
            assertThat(exported.get(1).getParentSpanId()).isEqualTo(exported.get(0).getSpanId());
        } finally {
            tracerProvider.close();
        }
    }
}
