package com.orynx.orchestrator.schedule;

import com.orynx.orchestrator.schedule.dto.*;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/schedules")
@RequiredArgsConstructor
public class ScheduleController {

    private final DurableScheduleService scheduleService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ScheduleResponse createSchedule(@Valid @RequestBody CreateScheduleRequest request) {
        return scheduleService.createSchedule(request);
    }

    @GetMapping
    public Page<ScheduleResponse> listSchedules(Pageable pageable) {
        return scheduleService.listSchedules(pageable);
    }

    @GetMapping("/{scheduleId}")
    public ScheduleResponse getSchedule(@PathVariable Long scheduleId) {
        return scheduleService.getSchedule(scheduleId);
    }

    @PutMapping("/{scheduleId}")
    public ScheduleResponse updateSchedule(
            @PathVariable Long scheduleId,
            @Valid @RequestBody UpdateScheduleRequest request
    ) {
        return scheduleService.updateSchedule(scheduleId, request);
    }

    @DeleteMapping("/{scheduleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSchedule(@PathVariable Long scheduleId) {
        scheduleService.deleteSchedule(scheduleId);
    }

    @PostMapping("/{scheduleId}/pause")
    public ScheduleResponse pauseSchedule(@PathVariable Long scheduleId) {
        return scheduleService.pauseSchedule(scheduleId);
    }

    @PostMapping("/{scheduleId}/resume")
    public ScheduleResponse resumeSchedule(@PathVariable Long scheduleId) {
        return scheduleService.resumeSchedule(scheduleId);
    }

    @PostMapping("/{scheduleId}/enable")
    public ScheduleResponse enableSchedule(@PathVariable Long scheduleId) {
        return scheduleService.enableSchedule(scheduleId);
    }

    @PostMapping("/{scheduleId}/disable")
    public ScheduleResponse disableSchedule(@PathVariable Long scheduleId) {
        return scheduleService.disableSchedule(scheduleId);
    }

    @GetMapping("/{scheduleId}/executions")
    public Page<ScheduleExecutionResponse> getScheduleExecutions(
            @PathVariable Long scheduleId,
            Pageable pageable
    ) {
        return scheduleService.getScheduleExecutions(scheduleId, pageable);
    }

    @GetMapping("/{scheduleId}/next-fire")
    public NextFirePreviewResponse getNextFirePreview(
            @PathVariable Long scheduleId,
            @RequestParam(defaultValue = "5") int count
    ) {
        return scheduleService.getNextFirePreview(scheduleId, count);
    }

    @GetMapping("/preview")
    public NextFirePreviewResponse previewCron(
            @RequestParam String cronExpression,
            @RequestParam String timezone,
            @RequestParam(defaultValue = "5") int count
    ) {
        return scheduleService.previewAdhocCron(cronExpression, timezone, count);
    }
}
