package com.orynx.execution.dag;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import com.orynx.execution.handler.*;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class Phase3DagRuntimeE2eTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer producer;
    private DagExecutionProperties props;
    private TaskHandlerRegistry registry;
    private ExecutionCoordinationService coordinationService;
    private DagExecutionCoordinator coordinator;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(6);
        executor.setMaxPoolSize(12);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("p3-e2e-");
        executor.initialize();

        producer = mock(ExecutionEventProducer.class);
        coordinationService = mock(ExecutionCoordinationService.class);
        when(coordinationService.isFenced(anyLong(), anyLong(), anyString())).thenReturn(false);

        registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(),
                new EchoTaskHandler(),
                new TransformTaskHandler(),
                new IfElseTaskHandler(),
                new SwitchTaskHandler(),
                new MergeTaskHandler(),
                new LoopTaskHandler(),
                new WaitTaskHandler(),
                new CallWorkflowTaskHandler("http://localhost:8082", "test-internal-token"),
                new DataMapTaskHandler(),
                new CsvParseTaskHandler(),
                new HtmlExtractTaskHandler()
        ));

        props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);

        coordinator = new DagExecutionCoordinator(
                executor, props, registry, null, producer,
                new WorkflowCancellationRegistry(), new WorkflowPauseRegistry(),
                coordinationService, new ActiveExecutionTracker(), MAPPER
        );
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdownTimeoutScheduler();
        executor.shutdown();
    }

    @Test
    void e2e1_manualConditionalWorkflow_dataMapIfElseBranchSkipAndMerge() throws Exception {
        long startNs = System.nanoTime();
        TaskExecutionRequest mapTask = TaskExecutionRequest.builder()
                .taskKey("map1")
                .name("Normalize Score")
                .taskType("DATA_MAP")
                .executionOrder(1)
                .config(Map.of(
                        "mappings", List.of(
                                Map.of("target", "score", "source", "{{input.rawScore}}", "type", "NUMBER"),
                                Map.of("target", "tier", "source", "{{input.tier}}", "type", "STRING")
                        )
                ))
                .build();

        TaskExecutionRequest ifTask = TaskExecutionRequest.builder()
                .taskKey("if1")
                .name("Check Threshold")
                .taskType("IF_ELSE")
                .executionOrder(2)
                .dependsOn(List.of("map1"))
                .config(Map.of(
                        "condition", Map.of(
                                "left", "{{tasks.map1.output.score}}",
                                "operator", "GTE",
                                "right", 80
                        )
                ))
                .build();

        TaskExecutionRequest trueBranch = TaskExecutionRequest.builder()
                .taskKey("approve")
                .name("Approve Path")
                .taskType("DATA_MAP")
                .executionOrder(3)
                .dependsOn(List.of("if1"))
                .when(Map.of("left", "{{tasks.if1.output.result}}", "operator", "EQ", "right", true))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "decision", "source", "APPROVED", "type", "STRING"))
                ))
                .build();

        TaskExecutionRequest falseBranch = TaskExecutionRequest.builder()
                .taskKey("reject")
                .name("Reject Path")
                .taskType("DATA_MAP")
                .executionOrder(4)
                .dependsOn(List.of("if1"))
                .when(Map.of("left", "{{tasks.if1.output.result}}", "operator", "EQ", "right", false))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "decision", "source", "REJECTED", "type", "STRING"))
                ))
                .build();

        TaskExecutionRequest mergeTask = TaskExecutionRequest.builder()
                .taskKey("merge1")
                .name("Join Outcome")
                .taskType("MERGE")
                .executionOrder(5)
                .dependsOn(List.of("approve", "reject"))
                .joinPolicy("ANY_SUCCESS")
                .config(Map.of("mode", "COMBINE_OBJECTS"))
                .build();

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(101L)
                .executionId(5001L)
                .userId(7L)
                .workflowName("E2E1 Manual Conditional")
                .executionMode("INITIAL")
                .input(Map.of("rawScore", "92", "tier", "PRO"))
                .tasks(List.of(mapTask, ifTask, trueBranch, falseBranch, mergeTask))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        System.out.println("[PERF] E2E1 DAG latency ms=" + elapsedMs);

        ArgumentCaptor<TaskCompletedEvent> taskCaptor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, times(5)).publishTaskCompleted(taskCaptor.capture());

        Map<String, TaskCompletedEvent> byKey = new HashMap<>();
        for (TaskCompletedEvent t : taskCaptor.getAllValues()) {
            byKey.put(t.getTaskKey(), t);
        }
        assertThat(byKey.get("approve").isSuccess()).isTrue();
        assertThat(byKey.get("approve").isSkipped()).isFalse();
        assertThat(byKey.get("reject").isSkipped()).isTrue();
        assertThat(byKey.get("merge1").isSuccess()).isTrue();

        Map<String, Object> mergeOut = MAPPER.readValue(byKey.get("merge1").getOutputJson(), MAP_TYPE);
        assertThat(mergeOut.get("sources")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .contains("approve")
                .doesNotContain("reject");

        ArgumentCaptor<WorkflowCompletedEvent> wfCaptor = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(producer).publishWorkflowCompleted(wfCaptor.capture());
        assertThat(wfCaptor.getValue().isSuccess()).isTrue();
    }

    @Test
    void e2e2And8_waitNodePausesWithoutSleepingThreadAndResumesAcrossRestart() throws Exception {
        TaskExecutionRequest waitTask = TaskExecutionRequest.builder()
                .taskKey("wait_node")
                .name("Durable Wait")
                .taskType("WAIT")
                .executionOrder(1)
                .config(Map.of("durationSeconds", 30))
                .build();

        TaskExecutionRequest afterWait = TaskExecutionRequest.builder()
                .taskKey("after_wait")
                .name("Post Wait Map")
                .taskType("DATA_MAP")
                .executionOrder(2)
                .dependsOn(List.of("wait_node"))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "resumed", "source", true, "type", "BOOLEAN"))
                ))
                .build();

        WorkflowExecutionRequestEvent initialReq = WorkflowExecutionRequestEvent.builder()
                .workflowId(102L)
                .executionId(5002L)
                .userId(7L)
                .workflowName("E2E2 Wait")
                .executionMode("INITIAL")
                .tasks(List.of(waitTask, afterWait))
                .build();

        long pauseStartNs = System.nanoTime();
        coordinator.executeDag(initialReq, 1L, "worker-a");
        long pauseElapsedMs = (System.nanoTime() - pauseStartNs) / 1_000_000L;
        System.out.println("[PERF] E2E2 WAIT pause latency ms=" + pauseElapsedMs);
        assertThat(pauseElapsedMs).isLessThan(1500L);

        ArgumentCaptor<WorkflowExecutionPausedEvent> pauseCaptor = ArgumentCaptor.forClass(WorkflowExecutionPausedEvent.class);
        verify(producer).publishWorkflowExecutionPaused(pauseCaptor.capture());
        assertThat(pauseCaptor.getValue().getHumanWaits()).hasSize(1);
        assertThat(pauseCaptor.getValue().getHumanWaits().get(0).getExpectedSignalName())
                .isEqualTo("timer_wait_wait_node");
        verify(producer, never()).publishWorkflowCompleted(any());

        ExecutionEventProducer producerAfterRestart = mock(ExecutionEventProducer.class);
        DagExecutionCoordinator restartedCoordinator = new DagExecutionCoordinator(
                executor, props, registry, null, producerAfterRestart,
                new WorkflowCancellationRegistry(), new WorkflowPauseRegistry(),
                coordinationService, new ActiveExecutionTracker(), MAPPER
        );
        try {
            WorkflowExecutionRequestEvent resumeReq = WorkflowExecutionRequestEvent.builder()
                    .workflowId(102L)
                    .executionId(5002L)
                    .userId(7L)
                    .workflowName("E2E2 Wait")
                    .executionMode("RESUME")
                    .completedTaskKeys(List.of("wait_node"))
                    .tasks(List.of(waitTask, afterWait))
                    .build();

            restartedCoordinator.executeDag(resumeReq, 2L, "worker-b");

            ArgumentCaptor<TaskCompletedEvent> resumedTaskCaptor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
            verify(producerAfterRestart).publishTaskCompleted(resumedTaskCaptor.capture());
            assertThat(resumedTaskCaptor.getValue().getTaskKey()).isEqualTo("after_wait");
            assertThat(resumedTaskCaptor.getValue().isSuccess()).isTrue();

            ArgumentCaptor<WorkflowCompletedEvent> wfDone = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
            verify(producerAfterRestart).publishWorkflowCompleted(wfDone.capture());
            assertThat(wfDone.getValue().isSuccess()).isTrue();
        } finally {
            restartedCoordinator.shutdownTimeoutScheduler();
        }
    }

    @Test
    void e2e5_sheetsRowsLoopAndMerge() {
        TaskExecutionRequest loopTask = TaskExecutionRequest.builder()
                .taskKey("loop_rows")
                .name("Iterate Sheet Rows")
                .taskType("LOOP")
                .executionOrder(1)
                .config(Map.of(
                        "items", "{{input.rows}}",
                        "mode", "COLLECT",
                        "maxIterations", 50
                ))
                .build();

        TaskExecutionRequest mergeTask = TaskExecutionRequest.builder()
                .taskKey("merge_rows")
                .name("Collect Loop Output")
                .taskType("MERGE")
                .executionOrder(2)
                .dependsOn(List.of("loop_rows"))
                .config(Map.of("mode", "COLLECT_ARRAY"))
                .build();

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(105L)
                .executionId(5005L)
                .userId(7L)
                .workflowName("E2E5 Sheets Loop Merge")
                .executionMode("INITIAL")
                .input(Map.of("rows", List.of(
                        Map.of("rowId", 2, "customer", "Acme"),
                        Map.of("rowId", 3, "customer", "Globex")
                )))
                .tasks(List.of(loopTask, mergeTask))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");

        ArgumentCaptor<TaskCompletedEvent> captor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, times(2)).publishTaskCompleted(captor.capture());
        assertThat(captor.getAllValues()).allMatch(TaskCompletedEvent::isSuccess);
        verify(producer).publishWorkflowCompleted(argThat(WorkflowCompletedEvent::isSuccess));
    }

    @Test
    void e2e6_csvParseLoopDataMap_andOversizedRejection() throws Exception {
        String csv = "name,notes,amount\n\"Alice, B.\",\"He said \"\"hi\"\"\nline2\",42.5\n\"Bob\",\"plain\",10";
        TaskExecutionRequest csvTask = TaskExecutionRequest.builder()
                .taskKey("csv1")
                .name("Parse CSV")
                .taskType("CSV_PARSE")
                .executionOrder(1)
                .config(Map.of("csv", "{{input.csv}}", "hasHeader", true))
                .build();

        TaskExecutionRequest loopTask = TaskExecutionRequest.builder()
                .taskKey("loop1")
                .name("Loop Rows")
                .taskType("LOOP")
                .executionOrder(2)
                .dependsOn(List.of("csv1"))
                .config(Map.of("items", "{{tasks.csv1.output.rows}}", "mode", "COLLECT", "maxIterations", 50))
                .build();

        TaskExecutionRequest mapTask = TaskExecutionRequest.builder()
                .taskKey("map1")
                .name("Summarize Count")
                .taskType("DATA_MAP")
                .executionOrder(3)
                .dependsOn(List.of("loop1"))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "total", "source", "{{tasks.loop1.output.count}}", "type", "NUMBER"))
                ))
                .build();

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(106L)
                .executionId(5006L)
                .userId(7L)
                .workflowName("E2E6 CSV Loop")
                .executionMode("INITIAL")
                .input(Map.of("csv", csv))
                .tasks(List.of(csvTask, loopTask, mapTask))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");

        ArgumentCaptor<TaskCompletedEvent> captor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, times(3)).publishTaskCompleted(captor.capture());
        TaskCompletedEvent csvDone = captor.getAllValues().stream()
                .filter(e -> "csv1".equals(e.getTaskKey())).findFirst().orElseThrow();
        Map<String, Object> csvOut = MAPPER.readValue(csvDone.getOutputJson(), MAP_TYPE);
        assertThat(csvOut.get("rowCount")).isEqualTo(2);

        CsvParseTaskHandler handler = new CsvParseTaskHandler();
        String bigCsv = "a,b\n" + "1,2\n".repeat(150_000);
        TaskHandlerResult bigResult = handler.execute(TaskHandlerContext.builder()
                .taskKey("big")
                .config(Map.of("csv", bigCsv))
                .build());
        assertThat(bigResult.isSuccess()).isFalse();
        assertThat(bigResult.isRetryable()).isFalse();
    }

    @Test
    void e2e7_htmlExtractSwitchBranch_stripsScriptsAndRoutesCase() {
        String html = "<div><script>alert(1)</script><span class=\"badge\" data-tier=\"GOLD\">VIP User</span></div>";
        TaskExecutionRequest htmlTask = TaskExecutionRequest.builder()
                .taskKey("html1")
                .name("Extract Badge")
                .taskType("HTML_EXTRACT")
                .executionOrder(1)
                .config(Map.of(
                        "html", "{{input.html}}",
                        "selectors", List.of(
                                Map.of("name", "tier", "selector", "span.badge", "mode", "ATTR", "attribute", "data-tier"),
                                Map.of("name", "label", "selector", "span.badge", "mode", "TEXT")
                        )
                ))
                .build();

        TaskExecutionRequest swTask = TaskExecutionRequest.builder()
                .taskKey("sw1")
                .name("Route Tier")
                .taskType("SWITCH")
                .executionOrder(2)
                .dependsOn(List.of("html1"))
                .config(Map.of(
                        "value", "{{tasks.html1.output.tier}}",
                        "cases", List.of(Map.of("name", "gold_case", "equals", "GOLD"))
                ))
                .build();

        TaskExecutionRequest goldBranch = TaskExecutionRequest.builder()
                .taskKey("gold_node")
                .name("Gold Handler")
                .taskType("DATA_MAP")
                .executionOrder(3)
                .dependsOn(List.of("sw1"))
                .when(Map.of("left", "{{tasks.sw1.output.branch}}", "operator", "EQ", "right", "gold_case"))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "vip", "source", true, "type", "BOOLEAN"))
                ))
                .build();

        TaskExecutionRequest defaultBranch = TaskExecutionRequest.builder()
                .taskKey("default_node")
                .name("Default Handler")
                .taskType("DATA_MAP")
                .executionOrder(4)
                .dependsOn(List.of("sw1"))
                .when(Map.of("left", "{{tasks.sw1.output.branch}}", "operator", "EQ", "right", "default"))
                .config(Map.of(
                        "mappings", List.of(Map.of("target", "vip", "source", false, "type", "BOOLEAN"))
                ))
                .build();

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .workflowId(107L)
                .executionId(5007L)
                .userId(7L)
                .workflowName("E2E7 HTML Switch")
                .executionMode("INITIAL")
                .input(Map.of("html", html))
                .tasks(List.of(htmlTask, swTask, goldBranch, defaultBranch))
                .build();

        coordinator.executeDag(event, 1L, "worker-1");

        ArgumentCaptor<TaskCompletedEvent> captor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(producer, times(4)).publishTaskCompleted(captor.capture());
        Map<String, TaskCompletedEvent> byKey = new HashMap<>();
        for (TaskCompletedEvent e : captor.getAllValues()) {
            byKey.put(e.getTaskKey(), e);
        }
        assertThat(byKey.get("html1").getOutputJson()).doesNotContain("alert(1)");
        assertThat(byKey.get("gold_node").isSuccess()).isTrue();
        assertThat(byKey.get("gold_node").isSkipped()).isFalse();
        assertThat(byKey.get("default_node").isSkipped()).isTrue();
        verify(producer).publishWorkflowCompleted(argThat(WorkflowCompletedEvent::isSuccess));
    }
}
