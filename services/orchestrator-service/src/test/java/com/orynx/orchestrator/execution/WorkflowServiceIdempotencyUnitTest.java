package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.kafka.ExecutionRequestProducer;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.kafka.WorkflowCancellationProducer;
import com.orynx.orchestrator.kafka.WorkflowPauseProducer;
import com.orynx.orchestrator.kafka.WorkflowResumeProducer;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowEventPublisher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowServiceIdempotencyUnitTest {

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
    private OutboxWriter outboxWriter;

    private WorkflowService workflowService;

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
        workflowService.setOutboxWriter(outboxWriter);
    }

    private Workflow sampleWorkflow(long id, long userId) {
        return Workflow.builder()
                .id(id)
                .userId(userId)
                .name("Sample")
                .goal("Goal")
                .status(WorkflowStatus.CREATED)
                .currentVersion(1)
                .maxConcurrentExecutions(1)
                .build();
    }

    @Test
    void existingIdempotencyKeyReturnsExistingExecutionWithoutCreatingNewExecutionOrOutbox() {
        Workflow wf = sampleWorkflow(10L, 100L);
        WorkflowExecution existing = WorkflowExecution.builder()
                .id(777L)
                .workflow(wf)
                .userId(100L)
                .idempotencyKey("idem-abc")
                .status(WorkflowStatus.RUNNING)
                .startedAt(1000L)
                .executionGeneration(1L)
                .versionNumber(1)
                .build();

        when(workflowRepository.findByIdAndUserIdForUpdate(10L, 100L)).thenReturn(Optional.of(wf));
        when(workflowExecutionRepository.findByWorkflowIdAndUserIdAndIdempotencyKey(10L, 100L, "idem-abc"))
                .thenReturn(Optional.of(existing));

        WorkflowExecutionResponse response = workflowService.startExecution(
                10L, new StartWorkflowExecutionRequest(), 100L, false, "  idem-abc  "
        );

        assertThat(response.getId()).isEqualTo(777L);
        assertThat(response.getStatus()).isEqualTo(WorkflowStatus.RUNNING);
        verify(workflowExecutionRepository, never()).saveAndFlush(any());
        verify(workflowExecutionRepository, never()).save(any());
        verifyNoInteractions(outboxWriter, executionRequestProducer);
    }

    @Test
    void concurrentDuplicateCollisionRecoversWinningExecutionViaLookup() {
        Workflow wf = sampleWorkflow(11L, 101L);
        WorkflowExecution winner = WorkflowExecution.builder()
                .id(888L)
                .workflow(wf)
                .userId(101L)
                .idempotencyKey("race-key")
                .status(WorkflowStatus.RUNNING)
                .startedAt(2000L)
                .executionGeneration(1L)
                .versionNumber(1)
                .build();

        when(workflowRepository.findByIdAndUserIdForUpdate(11L, 101L)).thenReturn(Optional.of(wf));
        when(workflowExecutionRepository.countByWorkflowIdAndStatusIn(any(), any())).thenReturn(0L);
        when(workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(11L))
                .thenReturn(List.of(WorkflowTask.builder().taskKey("t1").name("T1").taskType("ECHO").executionOrder(0).build()));
        when(workflowRepository.save(any())).thenReturn(wf);
        lenient().when(workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDescIdDesc(11L))
                .thenReturn(Optional.empty());
        lenient().when(workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(11L))
                .thenReturn(Optional.empty());
        when(workflowExecutionRepository.findByWorkflowIdAndUserIdAndIdempotencyKey(11L, 101L, "race-key"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(winner));
        when(workflowExecutionRepository.saveAndFlush(any()))
                .thenThrow(new DataIntegrityViolationException("duplicate key uk_workflow_executions_wf_user_idem_key"));

        WorkflowExecutionResponse response = workflowService.startExecution(
                11L, new StartWorkflowExecutionRequest(), 101L, false, "race-key"
        );

        assertThat(response.getId()).isEqualTo(888L);
        verifyNoInteractions(outboxWriter, executionRequestProducer);
    }

    @Test
    void invalidIdempotencyKeyFailsBeforeTouchingDatabase() {
        assertThatThrownBy(() -> workflowService.startExecution(
                10L, new StartWorkflowExecutionRequest(), 100L, false, "   "
        )).isInstanceOf(IllegalArgumentException.class);

        verify(workflowRepository, never()).findByIdAndUserIdForUpdate(any(), any());
    }
}
