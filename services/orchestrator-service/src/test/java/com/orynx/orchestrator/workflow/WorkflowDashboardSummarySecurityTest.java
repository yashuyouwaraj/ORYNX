package com.orynx.orchestrator.workflow;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.ExecutionRequestProducer;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.kafka.WorkflowCancellationProducer;
import com.orynx.orchestrator.kafka.WorkflowPauseProducer;
import com.orynx.orchestrator.kafka.WorkflowResumeProducer;
import com.orynx.orchestrator.workflow.dto.DashboardSummaryResponse;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowDashboardSummarySecurityTest {

    @Mock
    private WorkflowRepository workflowRepository;

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private WorkflowService createWorkflowService() {
        return new WorkflowService(
                workflowRepository,
                mock(KafkaProducer.class),
                mock(WorkflowEventPublisher.class),
                mock(WorkflowTaskRepository.class),
                mock(WorkflowExecutionEngine.class),
                mock(ExecutionRequestProducer.class),
                mock(WorkflowExecutionRepository.class),
                mock(WorkflowCancellationProducer.class),
                mock(WorkflowPauseProducer.class),
                mock(WorkflowResumeProducer.class)
        );
    }

    @Test
    void getDashboardSummaryFailsClosedWhenUserIdIsNull() {
        WorkflowService service = createWorkflowService();

        assertThatThrownBy(() -> service.getDashboardSummary(null))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(service::getDashboardSummary)
                .isInstanceOf(UnauthorizedException.class);

        verify(workflowRepository, never()).countGroupedByStatus();
    }

    @Test
    void getDashboardSummaryScopesQueriesToAuthenticatedUser() {
        WorkflowService service = createWorkflowService();
        when(workflowRepository.countGroupedByStatusByUserId(42L))
                .thenReturn(List.<Object[]>of(new Object[]{WorkflowStatus.COMPLETED, 3L}));

        UserContext.set(42L, "user@orynx.test");
        DashboardSummaryResponse summary = service.getDashboardSummary();

        assertThat(summary.getTotalWorkflows()).isEqualTo(3L);
        assertThat(summary.getCompletedWorkflows()).isEqualTo(3L);
        verify(workflowRepository).countGroupedByStatusByUserId(42L);
        verify(workflowRepository, never()).countGroupedByStatus();
    }
}
