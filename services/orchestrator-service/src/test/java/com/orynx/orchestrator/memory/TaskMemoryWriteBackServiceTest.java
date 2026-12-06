package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.memory.dto.UpsertMemoryResult;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TaskMemoryWriteBackServiceTest {

    @Mock
    private OrganizationalMemoryService organizationalMemoryService;

    @Mock
    private MemoryServiceClient memoryServiceClient;

    @Mock
    private WorkflowEventRecorder workflowEventRecorder;

    @Mock
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Test
    void appliesWriteBacksUsingPersistedWorkflowUserIdAndIsIdempotentOnRedelivery() {
        when(memoryServiceClient.isEnabled()).thenReturn(false);
        when(organizationalMemoryService.upsertForUser(eq(77L), any(UpsertMemoryRequest.class)))
                .thenReturn(mock(UpsertMemoryResult.class));

        Workflow wf = Workflow.builder().id(10L).userId(77L).name("WF").build();
        WorkflowExecution exec = WorkflowExecution.builder().id(500L).workflow(wf).executionGeneration(2L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(3L)
                .taskKey("research")
                .name("Research")
                .agentKey("researcher")
                .configJson("{\"memoryWrites\":[{\"scope\":\"EXECUTION\",\"memoryKey\":\"summary\",\"sourcePath\":\"output.summary\",\"ttlSeconds\":3600,\"tags\":[\"agent\"]},{\"scope\":\"AGENT\",\"memoryKey\":\"last_note\",\"sourcePath\":\"output.note\"}]}")
                .build();

        when(workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(500L, "research"))
                .thenReturn(Optional.of(WorkflowExecutionTask.builder()
                        .executionId(500L)
                        .taskKey("research")
                        .agentKey("researcher")
                        .configJson(task.getConfigJson())
                        .build()));

        TaskCompletedEvent event = TaskCompletedEvent.builder()
                .workflowId(10L)
                .taskKey("research")
                .generation(2L)
                .success(true)
                .outputJson("{\"summary\":\"findings\",\"note\":\"remember-this\"}")
                .build();

        TaskMemoryWriteBackService service = new TaskMemoryWriteBackService(
                organizationalMemoryService, memoryServiceClient, workflowEventRecorder, workflowExecutionTaskRepository
        );

        // Initial delivery + redelivery
        service.applyWriteBacks(wf, exec, task, event);
        service.applyWriteBacks(wf, exec, task, event);

        ArgumentCaptor<UpsertMemoryRequest> reqCaptor = ArgumentCaptor.forClass(UpsertMemoryRequest.class);
        verify(organizationalMemoryService, times(4)).upsertForUser(eq(77L), reqCaptor.capture());

        List<UpsertMemoryRequest> captured = reqCaptor.getAllValues();
        assertThat(captured.get(0).getScope()).isEqualTo(MemoryScope.EXECUTION);
        assertThat(captured.get(0).getScopeKey()).isEqualTo("500");
        assertThat(captured.get(0).getMemoryKey()).isEqualTo("summary");
        assertThat(captured.get(0).getValue()).isEqualTo("findings");
        assertThat(captured.get(0).getExpectedVersion()).isNull();
        assertThat(captured.get(0).getSourceAgentKey()).isEqualTo("researcher");
        assertThat(captured.get(0).getSourceExecutionId()).isEqualTo(500L);

        assertThat(captured.get(1).getScope()).isEqualTo(MemoryScope.AGENT);
        assertThat(captured.get(1).getScopeKey()).isEqualTo("researcher");
        assertThat(captured.get(1).getMemoryKey()).isEqualTo("last_note");
        assertThat(captured.get(1).getValue()).isEqualTo("remember-this");

        ArgumentCaptor<WorkflowEventRecorder.RecordRequest> evtCaptor = ArgumentCaptor.forClass(WorkflowEventRecorder.RecordRequest.class);
        verify(workflowEventRecorder, times(4)).record(evtCaptor.capture());
        assertThat(evtCaptor.getAllValues().get(0).getEventType()).isEqualTo("MEMORY_WRITE_APPLIED");
        assertThat(evtCaptor.getAllValues().get(0).getEventId()).isEqualTo("mem-write:500:2:research:0");
        assertThat(evtCaptor.getAllValues().get(1).getEventId()).isEqualTo("mem-write:500:2:research:1");
    }

    @Test
    void routesToMemoryServiceClientWhenEnabledAndKeepsFailuresNonFatal() {
        when(memoryServiceClient.isEnabled()).thenReturn(true);
        doThrow(new MemoryValidationException("Secret value rejected: Bearer ..."))
                .when(memoryServiceClient).upsertInternal(eq(88L), any(UpsertMemoryRequest.class));

        Workflow wf = Workflow.builder().id(11L).userId(88L).name("WF2").build();
        WorkflowExecution exec = WorkflowExecution.builder().id(600L).workflow(wf).executionGeneration(1L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(4L)
                .taskKey("fetch")
                .name("Fetch")
                .configJson("{\"memoryWrites\":[{\"scope\":\"WORKFLOW\",\"memoryKey\":\"missing_key\",\"sourcePath\":\"output.missing\"},{\"scope\":\"EXECUTION\",\"memoryKey\":\"bad_secret\",\"sourcePath\":\"output.secret\"}]}")
                .build();

        TaskCompletedEvent event = TaskCompletedEvent.builder()
                .workflowId(11L)
                .taskKey("fetch")
                .generation(1L)
                .success(true)
                .outputJson("{\"secret\":\"Bearer tok123456\"}")
                .build();

        TaskMemoryWriteBackService service = new TaskMemoryWriteBackService(
                organizationalMemoryService, memoryServiceClient, workflowEventRecorder, workflowExecutionTaskRepository
        );

        assertThatCode(() -> service.applyWriteBacks(wf, exec, task, event)).doesNotThrowAnyException();
        verify(organizationalMemoryService, never()).upsertForUser(any(), any());
        verify(memoryServiceClient, times(1)).upsertInternal(eq(88L), any(UpsertMemoryRequest.class));

        ArgumentCaptor<WorkflowEventRecorder.RecordRequest> evtCaptor = ArgumentCaptor.forClass(WorkflowEventRecorder.RecordRequest.class);
        verify(workflowEventRecorder, times(2)).record(evtCaptor.capture());
        assertThat(evtCaptor.getAllValues().get(0).getEventType()).isEqualTo("MEMORY_WRITE_SKIPPED");
        assertThat(evtCaptor.getAllValues().get(1).getEventType()).isEqualTo("MEMORY_WRITE_FAILED");
        assertThat(evtCaptor.getAllValues().get(1).getOutcome()).isEqualTo("FAILURE");
    }
}
