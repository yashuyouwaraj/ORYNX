package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.handler.EchoTaskHandler;
import com.orynx.execution.handler.HumanWaitTaskHandler;
import com.orynx.execution.handler.NoopTaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Step 61: Verifies DAG-native HUMAN_WAIT task execution, automatic pause with HumanWaitSpec,
 * durable checkpointing of externally-completed wait outputs on RESUME, downstream
 * {{tasks.<waitKey>.output.<field>}} resolution, final-node wait completion, and RECOVERY.
 */
class Step61DagHumanWaitTest {

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer eventProducer;
    private TaskCheckpointService checkpointService;
    private Map<String, WorkflowTaskCheckpoint> inMemoryCheckpoints;
    private DagExecutionCoordinator coordinator;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("step61-dag-test-");
        executor.initialize();

        eventProducer = mock(ExecutionEventProducer.class);
        checkpointService = mock(TaskCheckpointService.class);
        inMemoryCheckpoints = new ConcurrentHashMap<>();

        when(checkpointService.isOutboxConfigured()).thenReturn(false);
        when(checkpointService.loadCheckpointsByTaskKey(anyLong())).thenAnswer(inv -> Map.copyOf(inMemoryCheckpoints));
        when(checkpointService.markTaskRunning(anyLong(), anyString(), anyString(), anyString(),
                any(), any(), anyLong(), any(), anyInt())).thenAnswer(inv -> {
            String taskKey = inv.getArgument(1);
            WorkflowTaskCheckpoint existing = inMemoryCheckpoints.get(taskKey);
            if (existing != null && existing.getStatus() == TaskCheckpointStatus.COMPLETED) {
                return false;
            }
            inMemoryCheckpoints.put(taskKey, WorkflowTaskCheckpoint.builder()
                    .executionId(inv.getArgument(0))
                    .taskKey(taskKey)
                    .status(TaskCheckpointStatus.RUNNING)
                    .executionGeneration(inv.getArgument(6))
                    .build());
            return true;
        });
        doAnswer(inv -> {
            String taskKey = inv.getArgument(1);
            TaskCheckpointStatus status = inv.getArgument(6);
            String outJson = inv.getArgument(10);
            inMemoryCheckpoints.put(taskKey, WorkflowTaskCheckpoint.builder()
                    .executionId(inv.getArgument(0))
                    .taskKey(taskKey)
                    .status(status)
                    .executionGeneration(inv.getArgument(7))
                    .outputJson(outJson)
                    .build());
            return null;
        }).when(checkpointService).markTaskTerminal(anyLong(), anyString(), anyString(), anyString(),
                any(), any(), any(TaskCheckpointStatus.class), anyLong(), any(), anyInt(), any(), any());

        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(
                new NoopTaskHandler(),
                new EchoTaskHandler(),
                new HumanWaitTaskHandler()
        ));
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);

        coordinator = new DagExecutionCoordinator(
                executor,
                props,
                registry,
                checkpointService,
                eventProducer,
                null,
                null,
                null,
                null,
                new ObjectMapper()
        );
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdownTimeoutScheduler();
        executor.shutdown();
    }

    @Test
    void humanWaitTaskHandlerValidatesConfig() {
        HumanWaitTaskHandler handler = new HumanWaitTaskHandler();
        assertThat(handler.getTaskType()).isEqualTo("HUMAN_WAIT");

        TaskHandlerResult okApproval = handler.execute(TaskHandlerContext.builder()
                .taskKey("gate1")
                .config(Map.of("waitType", "APPROVAL", "prompt", "Approve release", "timeoutSeconds", 300))
                .build());
        assertThat(okApproval.isSuccess()).isTrue();
        assertThat(okApproval.isPauseRequested()).isTrue();
        assertThat(okApproval.getHumanWaitSpec().getTaskKey()).isEqualTo("gate1");
        assertThat(okApproval.getHumanWaitSpec().getWaitType()).isEqualTo("APPROVAL");
        assertThat(okApproval.getHumanWaitSpec().getTimeoutSeconds()).isEqualTo(300L);

        TaskHandlerResult okSignal = handler.execute(TaskHandlerContext.builder()
                .taskKey("sig1")
                .config(Map.of("waitType", "SIGNAL", "prompt", "Wait for QA", "expectedSignalName", "QA_Pass"))
                .build());
        assertThat(okSignal.isPauseRequested()).isTrue();
        assertThat(okSignal.getHumanWaitSpec().getExpectedSignalName()).isEqualTo("qa_pass");

        TaskHandlerResult missingSignal = handler.execute(TaskHandlerContext.builder()
                .taskKey("sig_bad")
                .config(Map.of("waitType", "SIGNAL", "prompt", "Wait"))
                .build());
        assertThat(missingSignal.isSuccess()).isFalse();
        assertThat(missingSignal.isRetryable()).isFalse();

        TaskHandlerResult badType = handler.execute(TaskHandlerContext.builder()
                .taskKey("bad")
                .config(Map.of("waitType", "UNKNOWN", "prompt", "Hello"))
                .build());
        assertThat(badType.isSuccess()).isFalse();
    }

    @Test
    void dagPausesOnHumanWaitCheckpointsApprovalOutputAndResolvesDownstreamDataflow() {
        TaskExecutionRequest prep = TaskExecutionRequest.builder()
                .taskKey("prep")
                .name("Prep")
                .taskType("NOOP")
                .executionOrder(1)
                .dependsOn(List.of())
                .build();
        TaskExecutionRequest waitNode = TaskExecutionRequest.builder()
                .taskKey("approve_deploy")
                .name("Approve Deploy")
                .taskType("HUMAN_WAIT")
                .executionOrder(2)
                .dependsOn(List.of("prep"))
                .config(Map.of(
                        "waitType", "APPROVAL",
                        "prompt", "{{input.promptText}}",
                        "timeoutSeconds", 600
                ))
                .build();
        TaskExecutionRequest deploy = TaskExecutionRequest.builder()
                .taskKey("deploy")
                .name("Deploy")
                .taskType("ECHO")
                .executionOrder(3)
                .dependsOn(List.of("approve_deploy"))
                .config(Map.of(
                        "ticket", "{{tasks.approve_deploy.output.ticket}}",
                        "approver", "{{tasks.approve_deploy.output.respondedByEmail}}"
                ))
                .build();

        // Run 1 (INITIAL, gen=1): prep completes, approve_deploy pauses execution, deploy does NOT run
        WorkflowExecutionRequestEvent initialEvent = WorkflowExecutionRequestEvent.builder()
                .workflowId(101L)
                .executionId(1001L)
                .workflowName("HITL Pipeline")
                .executionMode("INITIAL")
                .generation(1L)
                .input(Map.of("promptText", "Approve prod deployment"))
                .tasks(List.of(prep, waitNode, deploy))
                .build();

        coordinator.executeDag(initialEvent, 1L, "worker-1");

        ArgumentCaptor<WorkflowExecutionPausedEvent> pauseCaptor =
                ArgumentCaptor.forClass(WorkflowExecutionPausedEvent.class);
        verify(eventProducer).publishWorkflowExecutionPaused(pauseCaptor.capture());
        verify(eventProducer, never()).publishWorkflowCompleted(any());

        WorkflowExecutionPausedEvent pausedEvent = pauseCaptor.getValue();
        assertThat(pausedEvent.getWorkflowId()).isEqualTo(101L);
        assertThat(pausedEvent.getExecutionId()).isEqualTo(1001L);
        assertThat(pausedEvent.getGeneration()).isEqualTo(1L);
        assertThat(pausedEvent.getHumanWaits()).hasSize(1);
        WorkflowExecutionPausedEvent.HumanWaitSpec spec = pausedEvent.getHumanWaits().get(0);
        assertThat(spec.getTaskKey()).isEqualTo("approve_deploy");
        assertThat(spec.getWaitType()).isEqualTo("APPROVAL");
        assertThat(spec.getPrompt()).isEqualTo("Approve prod deployment");
        assertThat(spec.getTimeoutSeconds()).isEqualTo(600L);
        assertThat(inMemoryCheckpoints.get("deploy")).isNull();

        // Run 2 (RESUME, gen=2): orchestrator supplies completedTaskKeys + completedTaskOutputs
        WorkflowExecutionRequestEvent resumeEvent = WorkflowExecutionRequestEvent.builder()
                .workflowId(101L)
                .executionId(1001L)
                .workflowName("HITL Pipeline")
                .executionMode("RESUME")
                .resume(true)
                .generation(2L)
                .completedTaskKeys(List.of("prep", "approve_deploy"))
                .completedTaskOutputs(Map.of(
                        "approve_deploy", Map.of(
                                "ticket", "CHG-900",
                                "status", "APPROVED",
                                "respondedByEmail", "alice@orynx.io"
                        )
                ))
                .tasks(List.of(prep, waitNode, deploy))
                .build();

        coordinator.executeDag(resumeEvent, 2L, "worker-1");

        // Verify waitNode was durably checkpointed COMPLETED with its approval output
        assertThat(inMemoryCheckpoints.get("approve_deploy").getStatus()).isEqualTo(TaskCheckpointStatus.COMPLETED);
        assertThat(inMemoryCheckpoints.get("approve_deploy").getOutputJson()).contains("CHG-900");

        // Verify downstream deploy resolved {{tasks.approve_deploy.output.*}} and workflow completed
        ArgumentCaptor<TaskCompletedEvent> taskCompletedCaptor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, atLeastOnce()).publishTaskCompleted(taskCompletedCaptor.capture());
        TaskCompletedEvent deployDone = taskCompletedCaptor.getAllValues().stream()
                .filter(e -> "deploy".equals(e.getTaskKey()))
                .findFirst()
                .orElseThrow();
        assertThat(deployDone.isSuccess()).isTrue();
        assertThat(deployDone.getOutputJson()).contains("CHG-900").contains("alice@orynx.io");

        ArgumentCaptor<WorkflowCompletedEvent> wfDoneCaptor = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
        verify(eventProducer).publishWorkflowCompleted(wfDoneCaptor.capture());
        assertThat(wfDoneCaptor.getValue().isSuccess()).isTrue();
        assertThat(wfDoneCaptor.getValue().getGeneration()).isEqualTo(2L);
    }

    @Test
    void recoveryReusesDurablyCheckpointedHumanWaitOutputWithoutCompletedTaskOutputs() {
        TaskExecutionRequest waitNode = TaskExecutionRequest.builder()
                .taskKey("signal_gate")
                .name("Signal Gate")
                .taskType("HUMAN_WAIT")
                .executionOrder(1)
                .dependsOn(List.of())
                .config(Map.of("waitType", "SIGNAL", "prompt", "Wait", "expectedSignalName", "qa_ok"))
                .build();
        TaskExecutionRequest notify = TaskExecutionRequest.builder()
                .taskKey("notify")
                .name("Notify")
                .taskType("ECHO")
                .executionOrder(2)
                .dependsOn(List.of("signal_gate"))
                .config(Map.of("buildNumber", "{{tasks.signal_gate.output.build}}"))
                .build();

        // Simulate durable checkpoint already written during RESUME before worker crashed
        inMemoryCheckpoints.put("signal_gate", WorkflowTaskCheckpoint.builder()
                .executionId(2002L)
                .taskKey("signal_gate")
                .status(TaskCheckpointStatus.COMPLETED)
                .executionGeneration(2L)
                .outputJson("{\"build\":42,\"status\":\"SIGNALLED\"}")
                .build());

        WorkflowExecutionRequestEvent recoveryEvent = WorkflowExecutionRequestEvent.builder()
                .workflowId(202L)
                .executionId(2002L)
                .workflowName("Recovery HITL WF")
                .executionMode("RECOVERY")
                .generation(3L)
                .tasks(List.of(waitNode, notify))
                .build();

        coordinator.executeDag(recoveryEvent, 3L, "worker-2");

        ArgumentCaptor<TaskCompletedEvent> taskCompletedCaptor = ArgumentCaptor.forClass(TaskCompletedEvent.class);
        verify(eventProducer, atLeastOnce()).publishTaskCompleted(taskCompletedCaptor.capture());
        TaskCompletedEvent notifyDone = taskCompletedCaptor.getAllValues().stream()
                .filter(e -> "notify".equals(e.getTaskKey()))
                .findFirst()
                .orElseThrow();
        assertThat(notifyDone.isSuccess()).isTrue();
        assertThat(notifyDone.getOutputJson()).contains("42");

        verify(eventProducer).publishWorkflowCompleted(any(WorkflowCompletedEvent.class));
    }

    @Test
    void finalNodeHumanWaitCompletesWorkflowCleanlyOnResume() {
        TaskExecutionRequest finalGate = TaskExecutionRequest.builder()
                .taskKey("final_approval")
                .name("Final Approval")
                .taskType("HUMAN_WAIT")
                .executionOrder(1)
                .dependsOn(List.of())
                .config(Map.of("waitType", "APPROVAL", "prompt", "Final sign-off"))
                .build();

        WorkflowExecutionRequestEvent resumeFinal = WorkflowExecutionRequestEvent.builder()
                .workflowId(303L)
                .executionId(3003L)
                .workflowName("Final Gate WF")
                .executionMode("RESUME")
                .resume(true)
                .generation(2L)
                .completedTaskKeys(List.of("final_approval"))
                .completedTaskOutputs(Map.of("final_approval", Map.of("status", "APPROVED")))
                .tasks(List.of(finalGate))
                .build();

        coordinator.executeDag(resumeFinal, 2L, "worker-1");

        assertThat(inMemoryCheckpoints.get("final_approval").getStatus()).isEqualTo(TaskCheckpointStatus.COMPLETED);
        verify(eventProducer).publishWorkflowCompleted(any(WorkflowCompletedEvent.class));
        verify(eventProducer, never()).publishWorkflowExecutionPaused(any());
    }
}
