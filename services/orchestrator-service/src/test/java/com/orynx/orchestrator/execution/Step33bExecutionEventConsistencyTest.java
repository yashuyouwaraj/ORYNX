package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Step 33B: Verifies cross-topic task-completed vs workflow-completed race tolerance
 * in ExecutionEventConsumer while preserving strict generation fencing and terminal invariants.
 */
class Step33bExecutionEventConsistencyTest {

    private WorkflowTaskRepository taskRepository;
    private WorkflowExecutionRepository executionRepository;
    private WorkflowRepository workflowRepository;
    private ExecutionEventConsumer consumer;

    @BeforeEach
    void setUp() {
        taskRepository = mock(WorkflowTaskRepository.class);
        executionRepository = mock(WorkflowExecutionRepository.class);
        workflowRepository = mock(WorkflowRepository.class);
        consumer = new ExecutionEventConsumer(workflowRepository, taskRepository, executionRepository);
    }

    @Test
    void matchingGenerationTaskCompletedSettlesRunningTaskEvenIfWorkflowAlreadyCompleted() {
        Workflow wf = Workflow.builder().id(10L).name("wf-10").status(WorkflowStatus.COMPLETED).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(100L).workflow(wf).status(WorkflowStatus.COMPLETED).executionGeneration(2L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(1000L).workflow(wf).taskKey("t2").name("Task 2").executionOrder(2).status(TaskStatus.RUNNING).build();

        when(taskRepository.findByWorkflowIdAndTaskKey(10L, "t2")).thenReturn(Optional.of(task));
        when(workflowRepository.findById(10L)).thenReturn(Optional.of(wf));
        when(executionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(10L)).thenReturn(Optional.of(exec));

        TaskCompletedEvent event = new TaskCompletedEvent();
        event.setWorkflowId(10L);
        event.setWorkflowName("wf-10");
        event.setTaskKey("t2");
        event.setTaskName("Task 2");
        event.setExecutionOrder(2);
        event.setSuccess(true);
        event.setAttempts(1);
        event.setGeneration(2L);
        event.setOutputJson("{\"result\":42}");
        event.setEventId("wf:10:gen:2:task-completed:t2");

        consumer.consumeTaskCompleted(event);

        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(task.getOutputJson()).isEqualTo("{\"result\":42}");
        assertThat(task.getCompletedAt()).isNotNull();
        verify(taskRepository).save(task);
        assertThat(wf.getStatus()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(exec.getStatus()).isEqualTo(WorkflowStatus.COMPLETED);
    }

    @Test
    void staleOrUnversionedTaskCompletedStillSuppressedWhenWorkflowCompleted() {
        Workflow wf = Workflow.builder().id(11L).name("wf-11").status(WorkflowStatus.COMPLETED).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(101L).workflow(wf).status(WorkflowStatus.COMPLETED).executionGeneration(3L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(1001L).workflow(wf).taskKey("t1").name("Task 1").executionOrder(1).status(TaskStatus.RUNNING).build();

        when(taskRepository.findByWorkflowIdAndTaskKey(11L, "t1")).thenReturn(Optional.of(task));
        when(workflowRepository.findById(11L)).thenReturn(Optional.of(wf));
        when(executionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(11L)).thenReturn(Optional.of(exec));

        TaskCompletedEvent stale = new TaskCompletedEvent();
        stale.setWorkflowId(11L);
        stale.setTaskKey("t1");
        stale.setExecutionOrder(1);
        stale.setSuccess(true);
        stale.setGeneration(2L);
        consumer.consumeTaskCompleted(stale);

        TaskCompletedEvent unversioned = new TaskCompletedEvent();
        unversioned.setWorkflowId(11L);
        unversioned.setTaskKey("t1");
        unversioned.setExecutionOrder(1);
        unversioned.setSuccess(true);
        unversioned.setGeneration(null);
        consumer.consumeTaskCompleted(unversioned);

        assertThat(task.getStatus()).isEqualTo(TaskStatus.RUNNING);
        verify(taskRepository, never()).save(any());
    }

    @Test
    void cancelledWorkflowAlwaysSuppressesLateTaskCompletedEvenWithMatchingGeneration() {
        Workflow wf = Workflow.builder().id(12L).name("wf-12").status(WorkflowStatus.CANCELLED).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(102L).workflow(wf).status(WorkflowStatus.CANCELLED).executionGeneration(2L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(1002L).workflow(wf).taskKey("t1").name("Task 1").executionOrder(1).status(TaskStatus.RUNNING).build();

        when(taskRepository.findByWorkflowIdAndTaskKey(12L, "t1")).thenReturn(Optional.of(task));
        when(workflowRepository.findById(12L)).thenReturn(Optional.of(wf));
        when(executionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(12L)).thenReturn(Optional.of(exec));

        TaskCompletedEvent event = new TaskCompletedEvent();
        event.setWorkflowId(12L);
        event.setTaskKey("t1");
        event.setExecutionOrder(1);
        event.setSuccess(true);
        event.setGeneration(2L);
        consumer.consumeTaskCompleted(event);

        assertThat(task.getStatus()).isEqualTo(TaskStatus.RUNNING);
        verify(taskRepository, never()).save(any());
    }

    @Test
    void matchingGenerationTaskCompletedDoesNotOverwriteAlreadyCompletedTaskOnCompletedWorkflow() {
        Workflow wf = Workflow.builder().id(13L).name("wf-13").status(WorkflowStatus.COMPLETED).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(103L).workflow(wf).status(WorkflowStatus.COMPLETED).executionGeneration(2L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(1003L).workflow(wf).taskKey("t1").name("Task 1").executionOrder(1)
                .status(TaskStatus.COMPLETED).completedAt(12345L).build();

        when(taskRepository.findByWorkflowIdAndTaskKey(13L, "t1")).thenReturn(Optional.of(task));
        when(workflowRepository.findById(13L)).thenReturn(Optional.of(wf));
        when(executionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(13L)).thenReturn(Optional.of(exec));

        TaskCompletedEvent event = new TaskCompletedEvent();
        event.setWorkflowId(13L);
        event.setTaskKey("t1");
        event.setExecutionOrder(1);
        event.setSuccess(false);
        event.setGeneration(2L);
        consumer.consumeTaskCompleted(event);

        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        verify(taskRepository, never()).save(any());
    }
}
