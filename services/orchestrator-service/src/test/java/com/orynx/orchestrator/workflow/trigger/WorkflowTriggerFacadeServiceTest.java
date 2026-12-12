package com.orynx.orchestrator.workflow.trigger;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.form.FormTriggerService;
import com.orynx.orchestrator.schedule.DurableScheduleService;
import com.orynx.orchestrator.webhook.WebhookService;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.trigger.dto.WorkflowTriggersResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorkflowTriggerFacadeServiceTest {

    private WorkflowService workflowService;
    private DurableScheduleService scheduleService;
    private WebhookService webhookService;
    private FormTriggerService formTriggerService;
    private WorkflowTriggerFacadeService facadeService;

    @BeforeEach
    void setUp() {
        workflowService = mock(WorkflowService.class);
        scheduleService = mock(DurableScheduleService.class);
        webhookService = mock(WebhookService.class);
        formTriggerService = mock(FormTriggerService.class);
        facadeService = new WorkflowTriggerFacadeService(
                workflowService,
                scheduleService,
                webhookService,
                formTriggerService
        );
    }

    @AfterEach
    void clearUserContext() {
        UserContext.clear();
    }

    @Test
    void aggregatesAuthoritativePagesAfterOwnedWorkflowLookup() {
        UserContext.set(41L, "USER");
        Pageable pageable = PageRequest.of(0, 100);
        Workflow workflow = mock(Workflow.class);
        when(workflowService.getWorkflow(7L, 41L)).thenReturn(workflow);
        when(workflow.getCurrentVersion()).thenReturn(3);
        when(workflow.getScheduled()).thenReturn(true);
        when(workflow.getScheduledAt()).thenReturn(java.time.LocalDateTime.of(2026, 12, 12, 9, 30));
        when(scheduleService.listSchedulesForWorkflow(7L, pageable)).thenReturn(Page.empty(pageable));
        when(webhookService.listTriggersForWorkflow(7L, pageable)).thenReturn(Page.empty(pageable));
        when(formTriggerService.listTriggersForWorkflow(7L, pageable)).thenReturn(Page.empty(pageable));

        WorkflowTriggersResponse response = facadeService.getWorkflowTriggers(7L, pageable);

        assertThat(response.workflowId()).isEqualTo(7L);
        assertThat(response.currentVersion()).isEqualTo(3);
        assertThat(response.legacySchedule().scheduled()).isTrue();
        assertThat(response.legacySchedule().scheduledAt()).isEqualTo("2026-12-12T09:30");
        assertThat(response.schedules().getContent()).isEmpty();
        assertThat(response.webhooks().getContent()).isEmpty();
        assertThat(response.forms().getContent()).isEmpty();
        verify(workflowService).getWorkflow(7L, 41L);
        verify(scheduleService).listSchedulesForWorkflow(7L, pageable);
        verify(webhookService).listTriggersForWorkflow(7L, pageable);
        verify(formTriggerService).listTriggersForWorkflow(7L, pageable);
    }

    @Test
    void rejectsMissingAuthenticationBeforeQueryingWorkflowOrTriggers() {
        assertThatThrownBy(() -> facadeService.getWorkflowTriggers(7L, PageRequest.of(0, 20)))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessage("Authentication required");

        verifyNoInteractions(workflowService, scheduleService, webhookService, formTriggerService);
    }

    @Test
    void propagatesMissingOrCrossOwnerWorkflowAsNotFoundWithoutTriggerQueries() {
        UserContext.set(41L, "USER");
        Pageable pageable = PageRequest.of(0, 20);
        when(workflowService.getWorkflow(7L, 41L))
                .thenThrow(new WorkflowNotFoundException("Workflow not found: 7"));

        assertThatThrownBy(() -> facadeService.getWorkflowTriggers(7L, pageable))
                .isInstanceOf(WorkflowNotFoundException.class)
                .hasMessage("Workflow not found: 7");

        verifyNoInteractions(scheduleService, webhookService, formTriggerService);
    }
}
