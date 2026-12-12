package com.orynx.orchestrator.schedule;

import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.exception.WorkflowVersionConflictException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.common.util.PaginationUtils;
import com.orynx.orchestrator.schedule.dto.*;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class DurableScheduleService {

    private final WorkflowScheduleRepository scheduleRepository;
    private final ScheduleExecutionRepository scheduleExecutionRepository;
    private final WorkflowService workflowService;
    private final WorkflowVersionRepository workflowVersionRepository;
    private final CronScheduleCalculator cronCalculator;

    @Transactional
    public ScheduleResponse createSchedule(CreateScheduleRequest request) {
        return createSchedule(request, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse createSchedule(CreateScheduleRequest request, Long userId) {
        Workflow workflow = workflowService.getWorkflow(request.getWorkflowId(), userId);
        String normalizedCron = cronCalculator.normalizeAndValidateCron(request.getCronExpression());
        String tz = cronCalculator.validateTimezone(request.getTimezone()).getId();

        ScheduleVersionPolicy versionPolicy = request.getVersionPolicy() != null
                ? request.getVersionPolicy()
                : ScheduleVersionPolicy.CURRENT_VERSION_AT_FIRE_TIME;
        Integer pinnedVersion = validateVersionPolicy(workflow.getId(), versionPolicy, request.getPinnedVersionNumber());

        long nowMs = System.currentTimeMillis();
        boolean enabled = request.getEnabled() == null || request.getEnabled();
        Long nextFireAt = enabled
                ? cronCalculator.nextFireInstant(normalizedCron, tz, Instant.ofEpochMilli(nowMs)).toEpochMilli()
                : null;

        WorkflowSchedule schedule = WorkflowSchedule.builder()
                .workflow(workflow)
                .userId(userId)
                .name(request.getName().trim())
                .scheduleType(ScheduleType.CRON)
                .cronExpression(normalizedCron)
                .timezone(tz)
                .enabled(enabled)
                .paused(false)
                .nextFireAt(nextFireAt)
                .versionPolicy(versionPolicy)
                .pinnedVersionNumber(pinnedVersion)
                .missedFirePolicy(request.getMissedFirePolicy() != null ? request.getMissedFirePolicy() : MissedFirePolicy.SKIP)
                .concurrencyPolicy(request.getConcurrencyPolicy() != null ? request.getConcurrencyPolicy() : ScheduleConcurrencyPolicy.FORBID_OVERLAPPING)
                .scheduleGeneration(1L)
                .createdAt(nowMs)
                .updatedAt(nowMs)
                .build();

        WorkflowSchedule saved = scheduleRepository.save(schedule);
        return toResponse(saved);
    }

    @Transactional(readOnly = true)
    public Page<ScheduleResponse> listSchedules(Pageable pageable) {
        return listSchedules(pageable, UserContext.getUserId());
    }

    @Transactional(readOnly = true)
    public Page<ScheduleResponse> listSchedules(Pageable pageable, Long userId) {
        Long ownerId = requireUserId(userId);
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Direction.DESC, "id"),
                SetOfScheduleSortFields()
        );
        return scheduleRepository.findByUserIdOrderByIdDesc(ownerId, normalized)
                .map(this::toResponse);
    }

    @Transactional(readOnly = true)
    public Page<ScheduleResponse> listSchedulesForWorkflow(Long workflowId, Pageable pageable) {
        Long ownerId = requireUserId(UserContext.getUserId());
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Direction.DESC, "id"),
                SetOfScheduleSortFields()
        );
        return scheduleRepository.findByWorkflowIdAndUserId(workflowId, ownerId, normalized)
                .map(this::toResponse);
    }

    @Transactional(readOnly = true)
    public ScheduleResponse getSchedule(Long scheduleId) {
        return getSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional(readOnly = true)
    public ScheduleResponse getSchedule(Long scheduleId, Long userId) {
        return toResponse(findOwnedSchedule(scheduleId, userId));
    }

    @Transactional
    public ScheduleResponse updateSchedule(Long scheduleId, UpdateScheduleRequest request) {
        return updateSchedule(scheduleId, request, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse updateSchedule(Long scheduleId, UpdateScheduleRequest request, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);

        if (!Objects.equals(request.getExpectedVersion(), schedule.getVersion())) {
            throw new WorkflowVersionConflictException(
                    "Schedule " + scheduleId + " version conflict: expected "
                            + request.getExpectedVersion() + " but current is " + schedule.getVersion()
            );
        }

        String normalizedCron = cronCalculator.normalizeAndValidateCron(request.getCronExpression());
        String tz = cronCalculator.validateTimezone(request.getTimezone()).getId();
        Integer pinnedVersion = validateVersionPolicy(
                schedule.getWorkflow().getId(),
                request.getVersionPolicy(),
                request.getPinnedVersionNumber()
        );

        long nowMs = System.currentTimeMillis();
        schedule.setName(request.getName().trim());
        schedule.setCronExpression(normalizedCron);
        schedule.setTimezone(tz);
        schedule.setVersionPolicy(request.getVersionPolicy());
        schedule.setPinnedVersionNumber(pinnedVersion);
        schedule.setMissedFirePolicy(request.getMissedFirePolicy());
        schedule.setConcurrencyPolicy(request.getConcurrencyPolicy());
        schedule.setScheduleGeneration((schedule.getScheduleGeneration() != null ? schedule.getScheduleGeneration() : 1L) + 1L);
        schedule.setUpdatedAt(nowMs);
        // Fence any in-flight claim from an older generation
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);

        if (Boolean.TRUE.equals(schedule.getEnabled()) && !Boolean.TRUE.equals(schedule.getPaused())) {
            schedule.setNextFireAt(
                    cronCalculator.nextFireInstant(normalizedCron, tz, Instant.ofEpochMilli(nowMs)).toEpochMilli()
            );
        }

        WorkflowSchedule saved = scheduleRepository.save(schedule);
        return toResponse(saved);
    }

    @Transactional
    public ScheduleResponse pauseSchedule(Long scheduleId) {
        return pauseSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse pauseSchedule(Long scheduleId, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);
        if (Boolean.TRUE.equals(schedule.getPaused())) {
            return toResponse(schedule);
        }
        schedule.setPaused(true);
        schedule.setScheduleGeneration(schedule.getScheduleGeneration() + 1L);
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);
        schedule.setUpdatedAt(System.currentTimeMillis());
        return toResponse(scheduleRepository.save(schedule));
    }

    @Transactional
    public ScheduleResponse resumeSchedule(Long scheduleId) {
        return resumeSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse resumeSchedule(Long scheduleId, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);
        if (!Boolean.TRUE.equals(schedule.getPaused())) {
            return toResponse(schedule);
        }
        long nowMs = System.currentTimeMillis();
        schedule.setPaused(false);
        schedule.setScheduleGeneration(schedule.getScheduleGeneration() + 1L);
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);
        schedule.setUpdatedAt(nowMs);
        if (Boolean.TRUE.equals(schedule.getEnabled())) {
            schedule.setNextFireAt(
                    cronCalculator.nextFireInstant(schedule.getCronExpression(), schedule.getTimezone(), Instant.ofEpochMilli(nowMs)).toEpochMilli()
            );
        }
        return toResponse(scheduleRepository.save(schedule));
    }

    @Transactional
    public ScheduleResponse enableSchedule(Long scheduleId) {
        return enableSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse enableSchedule(Long scheduleId, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);
        if (Boolean.TRUE.equals(schedule.getEnabled())) {
            return toResponse(schedule);
        }
        long nowMs = System.currentTimeMillis();
        schedule.setEnabled(true);
        schedule.setScheduleGeneration(schedule.getScheduleGeneration() + 1L);
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);
        schedule.setUpdatedAt(nowMs);
        if (!Boolean.TRUE.equals(schedule.getPaused())) {
            schedule.setNextFireAt(
                    cronCalculator.nextFireInstant(schedule.getCronExpression(), schedule.getTimezone(), Instant.ofEpochMilli(nowMs)).toEpochMilli()
            );
        }
        return toResponse(scheduleRepository.save(schedule));
    }

    @Transactional
    public ScheduleResponse disableSchedule(Long scheduleId) {
        return disableSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional
    public ScheduleResponse disableSchedule(Long scheduleId, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);
        if (!Boolean.TRUE.equals(schedule.getEnabled())) {
            return toResponse(schedule);
        }
        schedule.setEnabled(false);
        schedule.setNextFireAt(null);
        schedule.setScheduleGeneration(schedule.getScheduleGeneration() + 1L);
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);
        schedule.setUpdatedAt(System.currentTimeMillis());
        return toResponse(scheduleRepository.save(schedule));
    }

    @Transactional
    public void deleteSchedule(Long scheduleId) {
        deleteSchedule(scheduleId, UserContext.getUserId());
    }

    @Transactional
    public void deleteSchedule(Long scheduleId, Long userId) {
        WorkflowSchedule schedule = findOwnedScheduleForUpdate(scheduleId, userId);
        // Workflow executions already dispatched remain intact in workflow_executions (FK on schedule_executions is separate)
        scheduleRepository.delete(schedule);
    }

    @Transactional(readOnly = true)
    public Page<ScheduleExecutionResponse> getScheduleExecutions(Long scheduleId, Pageable pageable) {
        return getScheduleExecutions(scheduleId, pageable, UserContext.getUserId());
    }

    @Transactional(readOnly = true)
    public Page<ScheduleExecutionResponse> getScheduleExecutions(Long scheduleId, Pageable pageable, Long userId) {
        findOwnedSchedule(scheduleId, userId);
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Order.desc("scheduledFireAt"), Sort.Order.desc("id")),
                java.util.Set.of("scheduledFireAt", "actualDispatchAt", "id")
        );
        return scheduleExecutionRepository
                .findByScheduleIdOrderByScheduledFireAtDescIdDesc(scheduleId, normalized)
                .map(this::toExecutionResponse);
    }

    @Transactional(readOnly = true)
    public NextFirePreviewResponse getNextFirePreview(Long scheduleId, int count) {
        return getNextFirePreview(scheduleId, count, UserContext.getUserId());
    }

    @Transactional(readOnly = true)
    public NextFirePreviewResponse getNextFirePreview(Long scheduleId, int count, Long userId) {
        WorkflowSchedule schedule = findOwnedSchedule(scheduleId, userId);
        Instant anchor = Instant.now();
        List<Long> upcoming = cronCalculator.previewNextFireInstants(
                        schedule.getCronExpression(), schedule.getTimezone(), anchor, count
                ).stream()
                .map(Instant::toEpochMilli)
                .toList();

        return NextFirePreviewResponse.builder()
                .scheduleId(schedule.getId())
                .cronExpression(schedule.getCronExpression())
                .timezone(schedule.getTimezone())
                .enabled(Boolean.TRUE.equals(schedule.getEnabled()))
                .paused(Boolean.TRUE.equals(schedule.getPaused()))
                .nextFireAt(schedule.getNextFireAt())
                .upcomingFireTimes(upcoming)
                .build();
    }

    public NextFirePreviewResponse previewAdhocCron(String cronExpression, String timezone, int count) {
        String normalizedCron = cronCalculator.normalizeAndValidateCron(cronExpression);
        String tz = cronCalculator.validateTimezone(timezone).getId();
        List<Long> upcoming = cronCalculator.previewNextFireInstants(
                        normalizedCron, tz, Instant.now(), count
                ).stream()
                .map(Instant::toEpochMilli)
                .toList();
        return NextFirePreviewResponse.builder()
                .scheduleId(null)
                .cronExpression(normalizedCron)
                .timezone(tz)
                .enabled(true)
                .paused(false)
                .nextFireAt(upcoming.isEmpty() ? null : upcoming.get(0))
                .upcomingFireTimes(upcoming)
                .build();
    }

    private Integer validateVersionPolicy(Long workflowId, ScheduleVersionPolicy policy, Integer pinnedVersionNumber) {
        if (policy == ScheduleVersionPolicy.PINNED_VERSION) {
            if (pinnedVersionNumber == null || pinnedVersionNumber < 1) {
                throw new IllegalArgumentException("pinnedVersionNumber >= 1 is required when versionPolicy is PINNED_VERSION");
            }
            workflowVersionRepository.findByWorkflowIdAndVersionNumber(workflowId, pinnedVersionNumber)
                    .orElseThrow(() -> new WorkflowNotFoundException(
                            "Workflow " + workflowId + " version " + pinnedVersionNumber + " not found"
                    ));
            return pinnedVersionNumber;
        }
        return null;
    }

    private Long requireUserId(Long userId) {
        if (userId == null) {
            throw new ScheduleAccessDeniedException("Authenticated user context is required");
        }
        return userId;
    }

    private WorkflowSchedule findOwnedSchedule(Long scheduleId, Long userId) {
        Long ownerId = requireUserId(userId);
        return scheduleRepository.findByIdAndUserId(scheduleId, ownerId)
                .orElseThrow(() -> new WorkflowNotFoundException("Schedule not found: " + scheduleId));
    }

    private WorkflowSchedule findOwnedScheduleForUpdate(Long scheduleId, Long userId) {
        Long ownerId = requireUserId(userId);
        return scheduleRepository.findByIdAndUserIdForUpdate(scheduleId, ownerId)
                .orElseThrow(() -> new WorkflowNotFoundException("Schedule not found: " + scheduleId));
    }

    private java.util.Set<String> SetOfScheduleSortFields() {
        return java.util.Set.of("id", "name", "nextFireAt", "lastFireAt", "createdAt", "updatedAt");
    }

    private ScheduleResponse toResponse(WorkflowSchedule s) {
        return ScheduleResponse.builder()
                .id(s.getId())
                .workflowId(s.getWorkflow() != null ? s.getWorkflow().getId() : null)
                .workflowName(s.getWorkflow() != null ? s.getWorkflow().getName() : null)
                .name(s.getName())
                .scheduleType(s.getScheduleType())
                .cronExpression(s.getCronExpression())
                .timezone(s.getTimezone())
                .enabled(Boolean.TRUE.equals(s.getEnabled()))
                .paused(Boolean.TRUE.equals(s.getPaused()))
                .nextFireAt(s.getNextFireAt())
                .lastFireAt(s.getLastFireAt())
                .versionPolicy(s.getVersionPolicy())
                .pinnedVersionNumber(s.getPinnedVersionNumber())
                .missedFirePolicy(s.getMissedFirePolicy())
                .concurrencyPolicy(s.getConcurrencyPolicy())
                .scheduleGeneration(s.getScheduleGeneration())
                .version(s.getVersion())
                .createdAt(s.getCreatedAt())
                .updatedAt(s.getUpdatedAt())
                .build();
    }

    private ScheduleExecutionResponse toExecutionResponse(ScheduleExecution e) {
        return ScheduleExecutionResponse.builder()
                .id(e.getId())
                .scheduleId(e.getScheduleId())
                .workflowId(e.getWorkflowId())
                .executionId(e.getExecutionId())
                .resolvedVersionId(e.getResolvedVersionId())
                .resolvedVersionNumber(e.getResolvedVersionNumber())
                .scheduledFireAt(e.getScheduledFireAt())
                .actualDispatchAt(e.getActualDispatchAt())
                .schedulerLatenessMs(e.getSchedulerLatenessMs())
                .dispatchStatus(e.getDispatchStatus())
                .missedFireHandled(Boolean.TRUE.equals(e.getMissedFireHandled()))
                .failureReason(e.getFailureReason())
                .scheduleGeneration(e.getScheduleGeneration())
                .createdAt(e.getCreatedAt())
                .build();
    }
}
