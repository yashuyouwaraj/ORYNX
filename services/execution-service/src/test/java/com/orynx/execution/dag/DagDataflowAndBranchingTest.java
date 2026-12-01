package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.TaskSkipReason;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.http.HttpCallTaskHandler;
import com.orynx.execution.http.HttpExecutionProperties;
import com.orynx.execution.http.SsrfProtectionValidator;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.secrets.SecretResolver;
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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Step 30 Phase 5: End-to-end DAG tests for inter-task dataflow, JSON_EXTRACT,
 * conditional branching (`when`), `ALL_SUCCESS`/`ANY_SUCCESS` joins, durable `SKIPPED`
 * checkpoint recovery, and adversarial security (dynamic SSRF, CRLF, second-order secret
 * injection, and echoed-secret redaction before JSON parsing).
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class DagDataflowAndBranchingTest {

    private HttpServer server;
    private int port;
    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer eventProducer;
    private TaskCheckpointService checkpointService;
    private DagExecutionCoordinator coordinator;

    private final AtomicReference<String> lastChargePath = new AtomicReference<>();
    private final AtomicReference<String> lastChargeBody = new AtomicReference<>();
    private final AtomicReference<String> lastChargeAuth = new AtomicReference<>();
    private final AtomicInteger fallbackHits = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        fallbackHits.set(0);
        lastChargePath.set(null);
        lastChargeBody.set(null);
        lastChargeAuth.set(null);

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();

        server.createContext("/order", ex -> {
            byte[] resp = "{\"customer\":{\"id\":\"cust-77\"},\"inStock\":true,\"items\":[{\"sku\":\"BK-1\",\"price\":49}]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.getResponseHeaders().add("Set-Cookie", "session=must-not-expose");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/charge/", ex -> {
            lastChargePath.set(ex.getRequestURI().getPath());
            lastChargeAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastChargeBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"charged\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/fallback", ex -> {
            fallbackHits.incrementAndGet();
            byte[] resp = "{\"fallback\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/malicious-ssrf", ex -> {
            byte[] resp = "{\"nextUrl\":\"http://169.254.169.254/latest/meta-data/\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/malicious-crlf", ex -> {
            byte[] resp = "{\"hdr\":\"ok\\r\\nX-Injected: evil\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/malicious-second-order", ex -> {
            byte[] resp = "{\"note\":\"{{secret:API_TOKEN}}\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/echo-secret-json", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            byte[] resp = ("{\"leaked\":\"" + auth + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        server.start();

        HttpExecutionProperties httpProps = new HttpExecutionProperties();
        httpProps.setMaxResponseBytes(32_768);
        SsrfProtectionValidator validator = new SsrfProtectionValidator(httpProps) {
            @Override
            public ValidatedTarget validateUri(URI u) {
                if (u != null && "dag.mock.local".equals(u.getHost())) {
                    return new ValidatedTarget(u, "dag.mock.local", port, InetAddress.getLoopbackAddress(), false);
                }
                return super.validateUri(u);
            }
        };
        SecretResolver secretResolver = (userId, key) -> {
            if (Long.valueOf(7L).equals(userId) && "API_TOKEN".equals(key)) {
                return Optional.of("sk-live-top-secret-777");
            }
            return Optional.empty();
        };

        HttpCallTaskHandler httpHandler = new HttpCallTaskHandler(validator, httpProps, secretResolver);
        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(),
                new EchoTaskHandler(),
                new TransformTaskHandler(),
                httpHandler
        ));

        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("step30-dag-");
        executor.initialize();

        eventProducer = mock(ExecutionEventProducer.class);
        checkpointService = mock(TaskCheckpointService.class);
        when(checkpointService.markTaskRunning(any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(true);
        when(checkpointService.loadCheckpointsByTaskKey(any())).thenReturn(Map.of());

        coordinator = new DagExecutionCoordinator(
                executor,
                new DagExecutionProperties(),
                registry,
                checkpointService,
                eventProducer,
                new WorkflowCancellationRegistry(),
                new WorkflowPauseRegistry(),
                mock(ExecutionCoordinationService.class),
                new ActiveExecutionTracker(),
                new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        if (coordinator != null) coordinator.shutdownTimeoutScheduler();
        if (executor != null) executor.shutdown();
        if (server != null) server.stop(0);
    }

    @Test
    void executesHttpJsonChainingConditionalBranchingAndAnySuccessJoinToWorkflowCompletion() {
        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(3001L).workflowName("Order-Pipeline").userId(7L).executionId(9001L)
                .executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder()
                                .taskKey("fetch").name("Fetch Order").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1).maxRetries(0)
                                .config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/order"))
                                .build(),
                        TaskExecutionRequest.builder()
                                .taskKey("charge").name("Charge Customer").taskType("HTTP_CALL")
                                .dependsOn(List.of("fetch")).executionOrder(2).maxRetries(0)
                                .when(Map.of("all", List.of(
                                        Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "EQ", "right", 200),
                                        Map.of("left", "{{tasks.fetch.output.json.inStock}}", "operator", "EQ", "right", true)
                                )))
                                .config(Map.of(
                                        "method", "POST",
                                        "url", "http://dag.mock.local:" + port + "/charge/{{tasks.fetch.output.json.customer.id}}",
                                        "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}"),
                                        "body", "{\"sku\":\"{{tasks.fetch.output.json.items[0].sku}}\"}"
                                ))
                                .build(),
                        TaskExecutionRequest.builder()
                                .taskKey("backorder").name("Backorder Fallback").taskType("HTTP_CALL")
                                .dependsOn(List.of("fetch")).executionOrder(3).maxRetries(0)
                                .when(Map.of("left", "{{tasks.fetch.output.json.inStock}}", "operator", "EQ", "right", false))
                                .config(Map.of("method", "POST", "url", "http://dag.mock.local:" + port + "/fallback"))
                                .build(),
                        TaskExecutionRequest.builder()
                                .taskKey("extract").name("Extract SKU").taskType("TRANSFORM")
                                .dependsOn(List.of("charge", "backorder")).executionOrder(4).maxRetries(0)
                                .joinPolicy("ANY_SUCCESS")
                                .config(Map.of(
                                        "operation", "JSON_EXTRACT",
                                        "source", "{{tasks.fetch.output.body}}",
                                        "path", "items[0].sku"
                                ))
                                .build()
                )).build();

        coordinator.executeDag(event, 1L, "worker-1");

        // Charge ran with dynamically bound URL + body + secret; Backorder was BRANCH_SKIPPED
        assertThat(lastChargePath.get()).isEqualTo("/charge/cust-77");
        assertThat(lastChargeBody.get()).isEqualTo("{\"sku\":\"BK-1\"}");
        assertThat(lastChargeAuth.get()).isEqualTo("Bearer sk-live-top-secret-777");
        assertThat(fallbackHits.get()).isZero();

        // Verify workflow COMPLETED (not failed by untaken branch!)
        ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap.capture());
        assertThat(wfCap.getValue().isSuccess()).isTrue();

        // Verify TaskCompletedEvent for backorder has skipped=true & skipReason=BRANCH_SKIPPED
        ArgumentCaptor<TaskCompletedEvent> taskCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(4)).publishTaskCompleted(taskCap.capture());
        Map<String, TaskCompletedEvent> byKey = new LinkedHashMap<>();
        taskCap.getAllValues().forEach(e -> byKey.put(e.getTaskKey(), e));

        assertThat(byKey.get("backorder").isSkipped()).isTrue();
        assertThat(byKey.get("backorder").getSkipReason()).isEqualTo(TaskSkipReason.BRANCH_SKIPPED.name());
        assertThat(byKey.get("extract").isSuccess()).isTrue();
        assertThat(byKey.get("extract").getOutputJson()).contains("\"value\":\"BK-1\"");
        // Set-Cookie must never appear in HTTP_CALL output headers
        assertThat(byKey.get("fetch").getOutputJson()).doesNotContain("must-not-expose");
    }

    @Test
    void propagatesDependencySkippedWhenAllBranchesSkippedAndNeverMasksFailureOnAnySuccess() {
        // Case 1: Both branches BRANCH_SKIPPED -> ANY_SUCCESS join becomes DEPENDENCY_SKIPPED -> workflow COMPLETED
        WorkflowExecutionRequestEvent allSkipped = WorkflowExecutionRequestEvent.builder()
                .workflowId(3002L).workflowName("All-Skipped").userId(7L).executionId(9002L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("root").name("Root").taskType("NOOP").dependsOn(List.of()).executionOrder(1).build(),
                        TaskExecutionRequest.builder().taskKey("b1").name("B1").taskType("NOOP").dependsOn(List.of("root")).executionOrder(2)
                                .when(Map.of("left", 1, "operator", "EQ", "right", 2)).build(),
                        TaskExecutionRequest.builder().taskKey("b2").name("B2").taskType("NOOP").dependsOn(List.of("root")).executionOrder(3)
                                .when(Map.of("left", 1, "operator", "EQ", "right", 3)).build(),
                        TaskExecutionRequest.builder().taskKey("join").name("Join").taskType("NOOP").dependsOn(List.of("b1", "b2"))
                                .joinPolicy("ANY_SUCCESS").executionOrder(4).build()
                )).build();

        coordinator.executeDag(allSkipped, 1L, "worker-1");

        ArgumentCaptor<WorkflowCompletedEvent> wfCap1 = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap1.capture());
        assertThat(wfCap1.getValue().isSuccess()).isTrue();

        ArgumentCaptor<TaskCompletedEvent> tc1 = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(4)).publishTaskCompleted(tc1.capture());
        TaskCompletedEvent joinEv = tc1.getAllValues().stream().filter(e -> "join".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertThat(joinEv.isSkipped()).isTrue();
        assertThat(joinEv.getSkipReason()).isEqualTo(TaskSkipReason.DEPENDENCY_SKIPPED.name());

        // Case 2: One branch FAILS, sibling succeeds -> ANY_SUCCESS join MUST be DEPENDENCY_FAILED -> workflow FAILED
        reset(eventProducer);
        WorkflowExecutionRequestEvent oneFailed = WorkflowExecutionRequestEvent.builder()
                .workflowId(3003L).workflowName("One-Failed").userId(7L).executionId(9003L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("ok").name("OK").taskType("NOOP").dependsOn(List.of()).executionOrder(1).build(),
                        TaskExecutionRequest.builder().taskKey("bad").name("Bad").taskType("TRANSFORM").dependsOn(List.of()).executionOrder(2)
                                .maxRetries(0).config(Map.of("operation", "UNKNOWN_OP")).build(),
                        TaskExecutionRequest.builder().taskKey("join").name("Join").taskType("NOOP").dependsOn(List.of("ok", "bad"))
                                .joinPolicy("ANY_SUCCESS").executionOrder(3).build()
                )).build();

        coordinator.executeDag(oneFailed, 1L, "worker-1");

        ArgumentCaptor<WorkflowCompletedEvent> wfCap2 = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap2.capture());
        assertThat(wfCap2.getValue().isSuccess()).isFalse();

        ArgumentCaptor<TaskCompletedEvent> tc2 = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, atLeast(2)).publishTaskCompleted(tc2.capture());
        TaskCompletedEvent failedJoin = tc2.getAllValues().stream().filter(e -> "join".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertThat(failedJoin.isSkipped()).isTrue();
        assertThat(failedJoin.getSkipReason()).isEqualTo(TaskSkipReason.DEPENDENCY_FAILED.name());
    }

    @Test
    void recoveryRestoresBranchSkippedCheckpointsDeterministicallyWithoutReEvaluatingUntakenBranch() {
        // Simulate worker crash after `fetch` COMPLETED and `backorder` was durably checkpointed BRANCH_SKIPPED
        Map<String, WorkflowTaskCheckpoint> prior = Map.of(
                "fetch", WorkflowTaskCheckpoint.builder()
                        .workflowId(3004L).taskKey("fetch").status(TaskCheckpointStatus.COMPLETED)
                        .executionGeneration(1L).outputJson("{\"statusCode\":200,\"json\":{\"customer\":{\"id\":\"cust-77\"},\"inStock\":true}}").build(),
                "charge", WorkflowTaskCheckpoint.builder()
                        .workflowId(3004L).taskKey("charge").status(TaskCheckpointStatus.COMPLETED)
                        .executionGeneration(1L).outputJson("{\"charged\":true}").build(),
                "backorder", WorkflowTaskCheckpoint.builder()
                        .workflowId(3004L).taskKey("backorder").status(TaskCheckpointStatus.SKIPPED)
                        .skipReason(TaskSkipReason.BRANCH_SKIPPED).executionGeneration(1L).build()
        );
        when(checkpointService.loadCheckpointsByTaskKey(9004L)).thenReturn(prior);

        WorkflowExecutionRequestEvent recovery = WorkflowExecutionRequestEvent.builder()
                .workflowId(3004L).workflowName("Recovered-Branch").userId(7L).executionId(9004L)
                .executionMode("RECOVERY")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("fetch").name("Fetch").taskType("NOOP").dependsOn(List.of()).executionOrder(1).build(),
                        TaskExecutionRequest.builder().taskKey("charge").name("Charge").taskType("NOOP").dependsOn(List.of("fetch")).executionOrder(2).build(),
                        // Even if `when` were true now, durable BRANCH_SKIPPED checkpoint MUST prevent re-execution!
                        TaskExecutionRequest.builder().taskKey("backorder").name("Backorder").taskType("HTTP_CALL")
                                .dependsOn(List.of("fetch")).executionOrder(3)
                                .config(Map.of("method", "POST", "url", "http://dag.mock.local:" + port + "/fallback")).build(),
                        TaskExecutionRequest.builder().taskKey("final").name("Final").taskType("ECHO")
                                .dependsOn(List.of("charge", "backorder")).joinPolicy("ANY_SUCCESS").executionOrder(4)
                                .config(Map.of("customer", "{{tasks.fetch.output.json.customer.id}}")).build()
                )).build();

        coordinator.executeDag(recovery, 2L, "worker-2");

        assertThat(fallbackHits.get()).as("Recovered BRANCH_SKIPPED task must never re-execute").isZero();
        ArgumentCaptor<WorkflowCompletedEvent> wfCap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfCap.capture());
        assertThat(wfCap.getValue().isSuccess()).isTrue();

        ArgumentCaptor<TaskCompletedEvent> tc = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(1)).publishTaskCompleted(tc.capture());
        assertThat(tc.getValue().getTaskKey()).isEqualTo("final");
        assertThat(tc.getValue().isSuccess()).isTrue();
        assertThat(tc.getValue().getOutputJson()).contains("cust-77");
    }

    @Test
    void enforcesSsrfCrlfSecondOrderSecretInjectionAndRedactedJsonParsingBoundaries() {
        // 1. Dynamic SSRF via malicious upstream response -> blocked non-retryable
        WorkflowExecutionRequestEvent ssrfDag = WorkflowExecutionRequestEvent.builder()
                .workflowId(3010L).workflowName("SSRF-Dynamic").userId(7L).executionId(9010L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("src").name("Src").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1).maxRetries(0)
                                .config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/malicious-ssrf")).build(),
                        TaskExecutionRequest.builder().taskKey("dst").name("Dst").taskType("HTTP_CALL")
                                .dependsOn(List.of("src")).executionOrder(2).maxRetries(0)
                                .config(Map.of("method", "GET", "url", "{{tasks.src.output.json.nextUrl}}")).build()
                )).build();
        coordinator.executeDag(ssrfDag, 1L, "w1");
        ArgumentCaptor<TaskCompletedEvent> ssrfCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(2)).publishTaskCompleted(ssrfCap.capture());
        TaskCompletedEvent ssrfDst = ssrfCap.getAllValues().stream().filter(e -> "dst".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertThat(ssrfDst.isSuccess()).isFalse();
        assertThat(ssrfDst.getErrorMessage()).contains("SSRF");

        // 2. Dynamic CRLF header injection via upstream response -> blocked
        reset(eventProducer);
        WorkflowExecutionRequestEvent crlfDag = WorkflowExecutionRequestEvent.builder()
                .workflowId(3011L).workflowName("CRLF-Dynamic").userId(7L).executionId(9011L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("src").name("Src").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1).maxRetries(0)
                                .config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/malicious-crlf")).build(),
                        TaskExecutionRequest.builder().taskKey("dst").name("Dst").taskType("HTTP_CALL")
                                .dependsOn(List.of("src")).executionOrder(2).maxRetries(0)
                                .config(Map.of(
                                        "method", "GET",
                                        "url", "http://dag.mock.local:" + port + "/order",
                                        "headers", Map.of("X-Custom", "{{tasks.src.output.json.hdr}}")
                                )).build()
                )).build();
        coordinator.executeDag(crlfDag, 1L, "w1");
        ArgumentCaptor<TaskCompletedEvent> crlfCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(2)).publishTaskCompleted(crlfCap.capture());
        TaskCompletedEvent crlfDst = crlfCap.getAllValues().stream().filter(e -> "dst".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertThat(crlfDst.isSuccess()).isFalse();
        assertThat(crlfDst.getErrorMessage()).contains("CRLF");

        // 3. Second-order secret injection via upstream response returning "{{secret:API_TOKEN}}" -> stays inert!
        reset(eventProducer);
        lastChargeBody.set(null);
        WorkflowExecutionRequestEvent secInjDag = WorkflowExecutionRequestEvent.builder()
                .workflowId(3012L).workflowName("Second-Order").userId(7L).executionId(9012L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("src").name("Src").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1).maxRetries(0)
                                .config(Map.of("method", "GET", "url", "http://dag.mock.local:" + port + "/malicious-second-order")).build(),
                        TaskExecutionRequest.builder().taskKey("dst").name("Dst").taskType("HTTP_CALL")
                                .dependsOn(List.of("src")).executionOrder(2).maxRetries(0)
                                .config(Map.of(
                                        "method", "POST",
                                        "url", "http://dag.mock.local:" + port + "/charge/second-order",
                                        "body", "{\"echo\":\"{{tasks.src.output.json.note}}\"}"
                                )).build()
                )).build();
        coordinator.executeDag(secInjDag, 1L, "w1");
        assertThat(lastChargeBody.get()).contains("{{secret:");
        assertThat(lastChargeBody.get()).doesNotContain("sk-live-top-secret-777");

        // 4. Echoed secret in JSON response -> redacted BEFORE `output.json` parsing so downstream never sees secret!
        reset(eventProducer);
        WorkflowExecutionRequestEvent echoDag = WorkflowExecutionRequestEvent.builder()
                .workflowId(3013L).workflowName("Echo-Redact").userId(7L).executionId(9013L).executionMode("INITIAL")
                .tasks(List.of(
                        TaskExecutionRequest.builder().taskKey("src").name("Src").taskType("HTTP_CALL")
                                .dependsOn(List.of()).executionOrder(1).maxRetries(0)
                                .config(Map.of(
                                        "method", "GET",
                                        "url", "http://dag.mock.local:" + port + "/echo-secret-json",
                                        "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}")
                                )).build(),
                        TaskExecutionRequest.builder().taskKey("down").name("Down").taskType("ECHO")
                                .dependsOn(List.of("src")).executionOrder(2).maxRetries(0)
                                .config(Map.of("val", "{{tasks.src.output.json.leaked}}")).build()
                )).build();
        coordinator.executeDag(echoDag, 1L, "w1");
        ArgumentCaptor<TaskCompletedEvent> echoCap = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, times(2)).publishTaskCompleted(echoCap.capture());
        TaskCompletedEvent downEv = echoCap.getAllValues().stream().filter(e -> "down".equals(e.getTaskKey())).findFirst().orElseThrow();
        assertThat(downEv.isSuccess()).isTrue();
        assertThat(downEv.getOutputJson()).contains("[REDACTED]").doesNotContain("sk-live-top-secret-777");
    }
}
