package com.orynx.orchestrator.workflow;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkflowSchedulerTest {

    @Mock
    private WorkflowRepository workflowRepository;

    @Mock
    private WorkflowService workflowService;

    @InjectMocks
    private WorkflowScheduler workflowScheduler;

    @Test
    @DisplayName("Should claim and start due workflows")
    void shouldClaimAndStartDueWorkflows() {
        Workflow wf1 = Workflow.builder().id(101L).name("Due-1").status(WorkflowStatus.CREATED).scheduled(true).build();
        Workflow wf2 = Workflow.builder().id(102L).name("Due-2").status(WorkflowStatus.CREATED).scheduled(true).build();

        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(List.of(wf1, wf2));
        when(workflowRepository.claimScheduledWorkflow(101L)).thenReturn(1);
        when(workflowRepository.claimScheduledWorkflow(102L)).thenReturn(1);

        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository).claimScheduledWorkflow(101L);
        verify(workflowService).startTriggeredExecution(eq(101L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        verify(workflowRepository).claimScheduledWorkflow(102L);
        verify(workflowService).startTriggeredExecution(eq(102L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        verify(workflowRepository, never()).releaseScheduledWorkflow(anyLong());
    }

    @Test
    @DisplayName("Should not start workflow if claim returns zero (already claimed by another instance)")
    void shouldNotStartIfClaimFails() {
        Workflow wf = Workflow.builder().id(201L).name("Contended-Workflow").status(WorkflowStatus.CREATED).scheduled(true).build();

        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(List.of(wf));
        when(workflowRepository.claimScheduledWorkflow(201L)).thenReturn(0);

        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository).claimScheduledWorkflow(201L);
        verify(workflowService, never()).startTriggeredExecution(anyLong(), any(), any(), anyBoolean(), any(), any());
        verify(workflowRepository, never()).releaseScheduledWorkflow(anyLong());
    }

    @Test
    @DisplayName("Should release claim when startWorkflow fails with exception")
    void shouldReleaseClaimWhenStartWorkflowFails() {
        Workflow wf = Workflow.builder().id(301L).name("Failing-Dispatch").status(WorkflowStatus.CREATED).scheduled(true).build();

        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(List.of(wf));
        when(workflowRepository.claimScheduledWorkflow(301L)).thenReturn(1);
        doThrow(new RuntimeException("Kafka dispatch connection error"))
                .when(workflowService).startTriggeredExecution(anyLong(), any(), any(), anyBoolean(), any(), any());

        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository).claimScheduledWorkflow(301L);
        verify(workflowService).startTriggeredExecution(eq(301L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        verify(workflowRepository).releaseScheduledWorkflow(301L);
    }

    @Test
    @DisplayName("Failure in one workflow should not prevent subsequent eligible workflows from executing")
    void shouldContinueProcessingWhenOneWorkflowFails() {
        Workflow wf1 = Workflow.builder().id(401L).name("Fail-Dispatch").status(WorkflowStatus.CREATED).scheduled(true).build();
        Workflow wf2 = Workflow.builder().id(402L).name("Succeed-Dispatch").status(WorkflowStatus.CREATED).scheduled(true).build();

        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(List.of(wf1, wf2));
        when(workflowRepository.claimScheduledWorkflow(401L)).thenReturn(1);
        doThrow(new RuntimeException("Kafka error on wf1"))
                .when(workflowService).startTriggeredExecution(anyLong(), any(), any(), anyBoolean(), any(), any());
        when(workflowRepository.claimScheduledWorkflow(402L)).thenReturn(1);

        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository).claimScheduledWorkflow(401L);
        verify(workflowService).startTriggeredExecution(eq(401L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        verify(workflowRepository).releaseScheduledWorkflow(401L);

        verify(workflowRepository).claimScheduledWorkflow(402L);
        verify(workflowService).startTriggeredExecution(eq(402L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
    }

    @Test
    @DisplayName("Should do nothing when no due workflows exist")
    void shouldDoNothingWhenNoDueWorkflows() {
        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(Collections.emptyList());

        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository, never()).claimScheduledWorkflow(anyLong());
        verify(workflowService, never()).startTriggeredExecution(anyLong(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    @DisplayName("Release claim exception should be safely caught and not terminate scheduler")
    void shouldHandleExceptionDuringReleaseGracefully() {
        Workflow wf = Workflow.builder().id(501L).name("Double-Fault").status(WorkflowStatus.CREATED).scheduled(true).build();

        when(workflowRepository.findDueScheduledWorkflows(any(LocalDateTime.class)))
                .thenReturn(List.of(wf));
        when(workflowRepository.claimScheduledWorkflow(501L)).thenReturn(1);
        doThrow(new RuntimeException("Start error"))
                .when(workflowService).startTriggeredExecution(anyLong(), any(), any(), anyBoolean(), any(), any());
        doThrow(new RuntimeException("DB error during release")).when(workflowRepository).releaseScheduledWorkflow(501L);

        // Must complete without throwing unhandled exception
        workflowScheduler.executeScheduledWorkflows();

        verify(workflowRepository).claimScheduledWorkflow(501L);
        verify(workflowService).startTriggeredExecution(eq(501L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        verify(workflowRepository).releaseScheduledWorkflow(501L);
    }

    @Test
    @DisplayName("Should evaluate due workflows in UTC regardless of JVM default timezone and forward userId")
    void shouldEvaluateInUtcAndForwardUserId() {
        TimeZone previousTz = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
        try {
            Workflow wf = Workflow.builder()
                    .id(601L)
                    .userId(42L)
                    .name("Timezone-Safe-Job")
                    .status(WorkflowStatus.CREATED)
                    .scheduled(true)
                    .build();

            org.mockito.ArgumentCaptor<LocalDateTime> nowCaptor = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
            when(workflowRepository.findDueScheduledWorkflows(nowCaptor.capture()))
                    .thenReturn(List.of(wf));
            when(workflowRepository.claimScheduledWorkflow(601L)).thenReturn(1);

            LocalDateTime beforeUtc = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5);
            workflowScheduler.executeScheduledWorkflows();
            LocalDateTime afterUtc = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(5);

            LocalDateTime queried = nowCaptor.getValue();
            assertThat(queried).isBetween(beforeUtc, afterUtc);
            assertThat(ChronoUnit.MINUTES.between(queried, LocalDateTime.now(ZoneOffset.UTC))).isZero();

            verify(workflowService).startTriggeredExecution(eq(601L), isNull(), eq(42L), eq(false), isNull(), eq("SCHEDULE"));
            verify(workflowService, never()).startTriggeredExecution(eq(601L), isNull(), isNull(), eq(false), isNull(), eq("SCHEDULE"));
        } finally {
            TimeZone.setDefault(previousTz);
        }
    }
}
