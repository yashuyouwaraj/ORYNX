package com.orynx.orchestrator.workflow.trigger.dto;

import com.orynx.orchestrator.form.dto.FormTriggerResponse;
import com.orynx.orchestrator.schedule.dto.ScheduleResponse;
import com.orynx.orchestrator.webhook.dto.WebhookTriggerResponse;
import org.springframework.data.domain.Page;

/**
 * Read-only aggregation of the authoritative trigger collections for one owned workflow.
 * Each page uses the same bounded page request independently.
 */
public record WorkflowTriggersResponse(
        Long workflowId,
        Integer currentVersion,
        Page<ScheduleResponse> schedules,
        Page<WebhookTriggerResponse> webhooks,
        Page<FormTriggerResponse> forms,
        LegacyScheduleMetadata legacySchedule
) {
    /**
     * Legacy one-shot workflow scheduling remains owned by WorkflowScheduler.
     * It is metadata only and is not represented as a durable recurring schedule.
     */
    public record LegacyScheduleMetadata(boolean scheduled, String scheduledAt) {
    }
}
