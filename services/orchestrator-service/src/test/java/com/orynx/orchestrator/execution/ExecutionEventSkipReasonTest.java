package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * S30-m-03 regression test: verifies orchestrator TaskCompletedEvent preserves skipReason
 * (BRANCH_SKIPPED, DEPENDENCY_SKIPPED, DEPENDENCY_FAILED) and remains backward-compatible
 * with legacy events omitting skipReason.
 */
class ExecutionEventSkipReasonTest {

    @Test
    void consumesSkipReasonsAndLegacyEventsWithoutSkipReason() {
        WorkflowRepository workflowRepo = mock(WorkflowRepository.class);
        WorkflowTaskRepository taskRepo = mock(WorkflowTaskRepository.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);

        ExecutionEventConsumer consumer = new ExecutionEventConsumer(
                workflowRepo,
                taskRepo,
                execRepo
        );

        Workflow wf = Workflow.builder().id(88L).name("Skip-WF").status(WorkflowStatus.RUNNING).userId(7L).build();
        when(workflowRepo.findById(88L)).thenReturn(Optional.of(wf));
        when(execRepo.findFirstByWorkflowIdOrderByStartedAtDesc(88L)).thenReturn(Optional.empty());

        List<String> reasons = java.util.Arrays.asList(
                "BRANCH_SKIPPED", "DEPENDENCY_SKIPPED", "DEPENDENCY_FAILED", null
        );
        for (int i = 0; i < reasons.size(); i++) {
            String reason = reasons.get(i);
            String key = "task-" + i;
            WorkflowTask task = WorkflowTask.builder()
                    .id((long) (100 + i)).taskKey(key).name("Task " + i)
                    .status(TaskStatus.PENDING).executionOrder(i + 1).workflow(wf).build();
            when(taskRepo.findByWorkflowIdAndTaskKey(88L, key)).thenReturn(Optional.of(task));

            TaskCompletedEvent event = TaskCompletedEvent.builder()
                    .workflowId(88L).workflowName("Skip-WF")
                    .taskKey(key).taskName("Task " + i).executionOrder(i + 1)
                    .success(false).skipped(true).skipReason(reason)
                    .generation(1L).eventId("ev-" + i)
                    .errorMessage("Skipped")
                    .build();

            assertThat(event.getSkipReason()).isEqualTo(reason);
            consumer.consumeTaskCompleted(event);
            assertThat(task.getStatus()).isEqualTo(TaskStatus.SKIPPED);
            verify(taskRepo).save(task);
        }
    }
}
