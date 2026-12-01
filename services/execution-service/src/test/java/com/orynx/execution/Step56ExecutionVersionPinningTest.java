package com.orynx.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.ExecutionCoordinationStatus;
import com.orynx.execution.coordination.ExecutionLeaseAcquisitionResult;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.coordination.WorkflowExecutionCoordinationRepository;
import com.orynx.execution.execution.WorkflowExecutionDispatcher;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.recovery.ExecutionRecoveryScanner;
import com.orynx.execution.worker.ExecutionWorkerProperties;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class Step56ExecutionVersionPinningTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void leaseAcquisitionRecordsPinnedVersionAndAllowsNewExecutionAfterTerminal() {
        WorkflowExecutionCoordinationRepository repo = mock(WorkflowExecutionCoordinationRepository.class);
        ExecutionCoordinationService service = new ExecutionCoordinationService(repo);

        // 1. Initial execution pinned to versionId=10, versionNumber=1
        when(repo.findByWorkflowIdForUpdate(1L)).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ExecutionLeaseAcquisitionResult initial = service.tryAcquireLease(
                1L, "wf", "exec-1", 120L, "{\"versionNumber\":1}", false, 1L, 10L, 1, false
        );
        assertThat(initial.isAcquired()).isTrue();
        assertThat(initial.getCoordination().getVersionId()).isEqualTo(10L);
        assertThat(initial.getCoordination().getVersionNumber()).isEqualTo(1);

        // 2. Completed workflow rejects duplicate INITIAL delivery (allowTerminalRestart=false)
        WorkflowExecutionCoordination completed = WorkflowExecutionCoordination.builder()
                .workflowId(1L)
                .status(ExecutionCoordinationStatus.COMPLETED)
                .generation(1L)
                .versionId(10L)
                .versionNumber(1)
                .acquiredAt(Instant.now())
                .build();
        when(repo.findByWorkflowIdForUpdate(1L)).thenReturn(Optional.of(completed));

        ExecutionLeaseAcquisitionResult dup = service.tryAcquireLease(
                1L, "wf", "exec-1", 120L, "{\"versionNumber\":1}", false, 1L, 10L, 1, false
        );
        assertThat(dup.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.DUPLICATE_TERMINAL);

        // 3. New execution (NEW_EXECUTION, generation=2, versionNumber=2) reclaims and updates version
        ExecutionLeaseAcquisitionResult newExec = service.tryAcquireLease(
                1L, "wf-v2", "exec-1", 120L, "{\"versionNumber\":2}", false, 2L, 20L, 2, true
        );
        assertThat(newExec.isAcquired()).isTrue();
        assertThat(newExec.getCoordination().getVersionId()).isEqualTo(20L);
        assertThat(newExec.getCoordination().getVersionNumber()).isEqualTo(2);
    }

    @Test
    void staleGenerationDoesNotReclaimExpiredActiveLease() {
        WorkflowExecutionCoordinationRepository repo = mock(WorkflowExecutionCoordinationRepository.class);
        ExecutionCoordinationService service = new ExecutionCoordinationService(repo);

        WorkflowExecutionCoordination activeGen2 = WorkflowExecutionCoordination.builder()
                .workflowId(9L)
                .status(ExecutionCoordinationStatus.RUNNING)
                .generation(2L)
                .versionId(20L)
                .versionNumber(2)
                .acquiredAt(Instant.now().minusSeconds(300))
                .leaseExpiresAt(Instant.now().minusSeconds(30))
                .build();
        when(repo.findByWorkflowIdForUpdate(9L)).thenReturn(Optional.of(activeGen2));

        ExecutionLeaseAcquisitionResult stale = service.tryAcquireLease(
                9L, "wf", "exec-1", 120L, "{\"versionNumber\":1}", false, 1L, 10L, 1, false
        );
        assertThat(stale.isAcquired()).isFalse();
        assertThat(stale.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.DUPLICATE_ACTIVE);
        verify(repo, never()).save(any());
    }

    @Test
    void scenario4_recoveryScannerPreservesOriginalPinnedV1Payload() throws Exception {
        ExecutionCoordinationService coordinationService = mock(ExecutionCoordinationService.class);
        WorkflowExecutionDispatcher dispatcher = mock(WorkflowExecutionDispatcher.class);
        ExecutionEventProducer producer = mock(ExecutionEventProducer.class);
        ExecutionWorkerProperties props = new ExecutionWorkerProperties();
        props.setLeaseDurationSeconds(120);
        props.setMaxRecoveryAttempts(3);

        ExecutionRecoveryScanner scanner = new ExecutionRecoveryScanner(
                coordinationService, dispatcher, producer, props, objectMapper
        );

        WorkflowExecutionRequestEvent v1Event = WorkflowExecutionRequestEvent.builder()
                .workflowId(5L)
                .workflowName("wf-v1")
                .executionId(50L)
                .generation(1L)
                .versionId(101L)
                .versionNumber(1)
                .executionMode("INITIAL")
                .tasks(List.of(TaskExecutionRequest.builder()
                        .taskKey("v1-task")
                        .name("V1 Task")
                        .taskType("NOOP")
                        .executionOrder(1)
                        .build()))
                .build();

        WorkflowExecutionCoordination abandoned = WorkflowExecutionCoordination.builder()
                .workflowId(5L)
                .workflowName("wf-v1")
                .status(ExecutionCoordinationStatus.RUNNING)
                .generation(1L)
                .versionId(101L)
                .versionNumber(1)
                .payloadJson(objectMapper.writeValueAsString(v1Event))
                .acquiredAt(Instant.now().minusSeconds(300))
                .leaseExpiresAt(Instant.now().minusSeconds(60))
                .build();

        WorkflowExecutionCoordination reclaimed = WorkflowExecutionCoordination.builder()
                .workflowId(5L)
                .workflowName("wf-v1")
                .status(ExecutionCoordinationStatus.DISPATCHED)
                .generation(2L)
                .versionId(101L)
                .versionNumber(1)
                .payloadJson(abandoned.getPayloadJson())
                .acquiredAt(Instant.now())
                .build();

        when(dispatcher.getInstanceId()).thenReturn("exec-2");
        when(coordinationService.reclaimForRecovery(5L, "exec-2", 120L, 3))
                .thenReturn(new ExecutionCoordinationService.RecoveryResult(
                        ExecutionCoordinationService.RecoveryOutcome.RECLAIMED, reclaimed));

        scanner.recoverExecution(abandoned);

        ArgumentCaptor<WorkflowExecutionRequestEvent> eventCaptor =
                ArgumentCaptor.forClass(WorkflowExecutionRequestEvent.class);
        verify(dispatcher).dispatch(eventCaptor.capture(), eq(2L));
        WorkflowExecutionRequestEvent recovered = eventCaptor.getValue();
        assertThat(recovered.getExecutionMode()).isEqualTo("RECOVERY");
        assertThat(recovered.getVersionId()).isEqualTo(101L);
        assertThat(recovered.getVersionNumber()).isEqualTo(1);
        assertThat(recovered.getTasks()).extracting(TaskExecutionRequest::getTaskKey).containsExactly("v1-task");
    }
}
