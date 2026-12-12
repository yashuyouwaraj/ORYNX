package com.orynx.orchestrator.workflow.trigger;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.form.FormTriggerService;
import com.orynx.orchestrator.schedule.DurableScheduleService;
import com.orynx.orchestrator.webhook.WebhookService;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.trigger.dto.WorkflowTriggersResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class WorkflowTriggerFacadeService {

    private final WorkflowService workflowService;
    private final DurableScheduleService scheduleService;
    private final WebhookService webhookService;
    private final FormTriggerService formTriggerService;

    @Transactional(readOnly = true)
    public WorkflowTriggersResponse getWorkflowTriggers(Long workflowId, Pageable pageable) {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }

        // The workflow lookup is the ownership boundary and intentionally returns 404
        // for missing or cross-owner workflows before any trigger data is queried.
        Workflow workflow = workflowService.getWorkflow(workflowId, userId);
        boolean legacyScheduled = Boolean.TRUE.equals(workflow.getScheduled());

        return new WorkflowTriggersResponse(
                workflowId,
                workflow.getCurrentVersion(),
                scheduleService.listSchedulesForWorkflow(workflowId, pageable),
                webhookService.listTriggersForWorkflow(workflowId, pageable),
                formTriggerService.listTriggersForWorkflow(workflowId, pageable),
                new WorkflowTriggersResponse.LegacyScheduleMetadata(
                        legacyScheduled,
                        legacyScheduled && workflow.getScheduledAt() != null
                                ? workflow.getScheduledAt().toString()
                                : null
                )
        );
    }
}
