package com.orynx.execution.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.dag.DagExecutionCoordinator;
import com.orynx.execution.dag.DagExecutionProperties;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class DagHttpIntegrationTest {

    private ThreadPoolTaskExecutor executor;
    private HttpServer server;
    private int port;
    private final AtomicInteger calls404 = new AtomicInteger(0);
    private final AtomicInteger calls503 = new AtomicInteger(0);
    private ExecutionEventProducer producer;
    private DagExecutionCoordinator coordinator;

    @BeforeEach
    void setUp() throws Exception {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(50);
        executor.initialize();

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/ok", ex -> {
            byte[] resp = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.createContext("/not-found", ex -> {
            calls404.incrementAndGet();
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/flaky-503", ex -> {
            if (calls503.incrementAndGet() == 1) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
            } else {
                byte[] resp = "{\"recovered\":true}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            }
        });
        server.start();

        HttpExecutionProperties httpProps = new HttpExecutionProperties();
        SsrfProtectionValidator validator = new SsrfProtectionValidator(httpProps) {
            @Override
            public ValidatedTarget validateUrl(String rawUrl) {
                if (rawUrl != null && rawUrl.contains("dag.mock.local")) {
                    return new ValidatedTarget(java.net.URI.create(rawUrl), "dag.mock.local", port, InetAddress.getLoopbackAddress(), false);
                }
                return super.validateUrl(rawUrl);
            }
        };
        HttpCallTaskHandler httpHandler = new HttpCallTaskHandler(
                validator, httpProps, (uid, key) -> Optional.of("secret-val-123"));

        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(), new EchoTaskHandler(), new TransformTaskHandler(), new SimulatedTaskHandler(), httpHandler
        ));

        producer = mock(ExecutionEventProducer.class);
        ExecutionCoordinationService coordService = mock(ExecutionCoordinationService.class);
        when(coordService.isFenced(anyLong(), anyLong(), anyString())).thenReturn(false);

        coordinator = new DagExecutionCoordinator(
                executor, new DagExecutionProperties(), registry, null, producer,
                new WorkflowCancellationRegistry(), new WorkflowPauseRegistry(),
                coordService, new ActiveExecutionTracker(), new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdownTimeoutScheduler();
        server.stop(0);
        executor.shutdown();
    }

    @Test
    void mixedDagExecutesNoopHttpCallAndTransformAndRespectsRetryClassification() {
        // 1. Mixed DAG: NOOP -> HTTP_CALL (503 then 200 retry!) -> TRANSFORM
        WorkflowExecutionRequestEvent mixed = WorkflowExecutionRequestEvent.builder()
                .workflowId(950L).workflowName("Mixed-HTTP-DAG").userId(7L).generation(1L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("A").name("Prep").taskType("NOOP").executionOrder(1).dependsOn(List.of()).build(),
                        TaskExecutionRequest.builder().taskKey("B").name("Call").taskType("HTTP_CALL").executionOrder(2).dependsOn(List.of("A"))
                                .maxRetries(2).config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/flaky-503")).build(),
                        TaskExecutionRequest.builder().taskKey("C").name("Merge").taskType("TRANSFORM").executionOrder(3).dependsOn(List.of("B"))
                                .config(Map.of("operation", "MERGE_UPSTREAM")).build()
                )).build();

        coordinator.executeDag(mixed, 1L, "w1");
        assertThat(calls503.get()).isEqualTo(2);
        verify(producer).publishWorkflowCompleted(argThat(wf -> wf.getWorkflowId().equals(950L) && wf.isSuccess()));

        // 2. Non-retryable 404 fails fast on attempt 1 even when maxRetries=3
        WorkflowExecutionRequestEvent failFast = WorkflowExecutionRequestEvent.builder()
                .workflowId(951L).workflowName("HTTP-404-FailFast").userId(7L).generation(1L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("X").name("NotFound").taskType("HTTP_CALL").executionOrder(1).dependsOn(List.of())
                                .maxRetries(3).config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/not-found")).build()
                )).build();

        coordinator.executeDag(failFast, 1L, "w1");
        assertThat(calls404.get()).isEqualTo(1);
        ArgumentCaptor<TaskCompletedEvent> cap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, atLeast(1)).publishTaskCompleted(cap.capture());
        assertThat(cap.getAllValues().stream().filter(e -> "X".equals(e.getTaskKey())).findFirst())
                .isPresent()
                .get()
                .satisfies(ev -> {
                    assertThat(ev.isSuccess()).isFalse();
                    assertThat(ev.getAttempts()).isEqualTo(1);
                });
    }
}
