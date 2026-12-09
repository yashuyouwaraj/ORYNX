package com.orynx.orchestrator.chain;

import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.ExecutionRequestProducer;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.kafka.WorkflowCancellationProducer;
import com.orynx.orchestrator.kafka.WorkflowPauseProducer;
import com.orynx.orchestrator.kafka.WorkflowResumeProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowEventPublisher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowChainUnitTest {

    @Mock
    private WorkflowRepository workflowRepository;
    @Mock
    private KafkaProducer kafkaProducer;
    @Mock
    private WorkflowEventPublisher workflowEventPublisher;
    @Mock
    private WorkflowTaskRepository workflowTaskRepository;
    @Mock
    private WorkflowExecutionEngine workflowExecutionEngine;
    @Mock
    private ExecutionRequestProducer executionRequestProducer;
    @Mock
    private WorkflowExecutionRepository workflowExecutionRepository;
    @Mock
    private WorkflowCancellationProducer workflowCancellationProducer;
    @Mock
    private WorkflowPauseProducer workflowPauseProducer;
    @Mock
    private WorkflowResumeProducer workflowResumeProducer;
    @Mock
    private WorkflowChainStore chainStore;
    @Mock
    private WorkflowService mockWorkflowService;
    @Mock
    private WorkflowVersionRepository workflowVersionRepository;

    private WorkflowService workflowService;
    private WorkflowChainDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        workflowService = new WorkflowService(
                workflowRepository,
                kafkaProducer,
                workflowEventPublisher,
                workflowTaskRepository,
                workflowExecutionEngine,
                executionRequestProducer,
                workflowExecutionRepository,
                workflowCancellationProducer,
                workflowPauseProducer,
                workflowResumeProducer
        );
        workflowService.setWorkflowVersionRepository(workflowVersionRepository);
        dispatcher = new WorkflowChainDispatcher(workflowRepository, chainStore, mockWorkflowService);
    }

    private CreateWorkflowTaskRequest sampleTask() {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("t1");
        task.setName("T1");
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hi"));
        return task;
    }

    @Test
    void createWorkflowRejectsAutoTriggerWithoutDependencyAndCrossOwnerDependency() {
        CreateWorkflowRequest noDepReq = new CreateWorkflowRequest();
        noDepReq.setName("Child");
        noDepReq.setGoal("Goal");
        noDepReq.setAutoTriggerOnDependency(true);
        noDepReq.setTasks(List.of(sampleTask()));

        assertThatThrownBy(() -> workflowService.createWorkflow(noDepReq, 10L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("autoTriggerOnDependency requires dependsOnWorkflowId");

        CreateWorkflowRequest crossOwnerReq = new CreateWorkflowRequest();
        crossOwnerReq.setName("Child");
        crossOwnerReq.setGoal("Goal");
        crossOwnerReq.setDependsOnWorkflowId(99L);
        crossOwnerReq.setAutoTriggerOnDependency(true);
        crossOwnerReq.setTasks(List.of(sampleTask()));

        when(workflowRepository.findByIdAndUserId(99L, 10L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> workflowService.createWorkflow(crossOwnerReq, 10L))
                .isInstanceOf(WorkflowNotFoundException.class);
    }

    @Test
    void updateWorkflowRejectsMultiHopDependencyCycles() {
        Workflow wfA = Workflow.builder().id(1L).userId(10L).status(WorkflowStatus.CREATED).currentVersion(1).build();
        Workflow wfB = Workflow.builder().id(2L).userId(10L).status(WorkflowStatus.CREATED).currentVersion(1)
                .dependsOnWorkflow(wfA).build();
        Workflow wfC = Workflow.builder().id(3L).userId(10L).status(WorkflowStatus.CREATED).currentVersion(1)
                .dependsOnWorkflow(wfB).build();

        when(workflowRepository.findByIdAndUserIdForUpdate(1L, 10L)).thenReturn(Optional.of(wfA));
        when(workflowRepository.findByIdAndUserId(3L, 10L)).thenReturn(Optional.of(wfC));

        UpdateWorkflowRequest req = new UpdateWorkflowRequest();
        req.setName("A");
        req.setGoal("Goal");
        req.setExpectedVersion(1);
        req.setDependsOnWorkflowId(3L);
        req.setAutoTriggerOnDependency(true);
        req.setTasks(List.of(sampleTask()));

        assertThatThrownBy(() -> workflowService.updateWorkflow(1L, req, 10L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Dependency cycle detected");
    }

    @Test
    void dispatcherIsolatesSiblingFailuresAndAppliesBoundedBackoff() {
        Workflow parent = Workflow.builder().id(1L).userId(10L).build();
        Workflow child1 = Workflow.builder().id(2L).userId(10L).dependsOnWorkflow(parent).autoTriggerOnDependency(true).build();
        Workflow child2 = Workflow.builder().id(3L).userId(10L).dependsOnWorkflow(parent).autoTriggerOnDependency(true).build();

        WorkflowChainDispatch d1 = new WorkflowChainDispatch(
                100L, 1L, 50L, 2L, 10L, "wf-chain:50:2", 1, 1000L, 1,
                WorkflowChainDispatchStatus.CLAIMED, 0, 5, Instant.now(), "w1", Instant.now().plusSeconds(30), null, null
        );
        WorkflowChainDispatch d2 = new WorkflowChainDispatch(
                101L, 1L, 50L, 3L, 10L, "wf-chain:50:3", 1, 1000L, 1,
                WorkflowChainDispatchStatus.CLAIMED, 0, 5, Instant.now(), "w1", Instant.now().plusSeconds(30), null, null
        );

        when(chainStore.claimBatch("w1", 20, 30L)).thenReturn(List.of(d1, d2));
        when(workflowRepository.findById(2L)).thenReturn(Optional.of(child1));
        when(workflowRepository.findById(3L)).thenReturn(Optional.of(child2));
        when(mockWorkflowService.startChainedExecution(eq(2L), any(), eq(10L), eq("wf-chain:50:2"), eq(50L), eq(1)))
                .thenThrow(new IllegalStateException("maxConcurrentExecutions reached"));
        when(mockWorkflowService.startChainedExecution(eq(3L), any(), eq(10L), eq("wf-chain:50:3"), eq(50L), eq(1)))
                .thenReturn(WorkflowExecutionResponse.builder().id(300L).status(WorkflowStatus.RUNNING).build());

        int dispatched = dispatcher.pollAndDispatchOnce("w1");

        assertThat(dispatched).isEqualTo(1);
        verify(chainStore).markRetryWait(eq(100L), eq("w1"), eq(1), any(Instant.class), eq("maxConcurrentExecutions reached"));
        verify(chainStore).markDispatched(101L, "w1", 300L);
        assertThat(dispatcher.computeBackoffMs(1)).isEqualTo(2_000L);
        assertThat(dispatcher.computeBackoffMs(2)).isEqualTo(4_000L);
        assertThat(dispatcher.computeBackoffMs(10)).isEqualTo(60_000L);
    }
}
