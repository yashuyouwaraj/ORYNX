package com.orynx.orchestrator.schedule;

import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.version.WorkflowVersion;
import com.orynx.orchestrator.workflow.version.WorkflowVersionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Durable distributed schedule claim & dispatch engine.
 * Uses PostgreSQL FOR UPDATE SKIP LOCKED claiming, lease expiration/reclaim,
 * schedule generation + claim token fencing, pre-execution CLAIMED reservation
 * backed by uk_sched_exec_logical_key, and non-nested REQUIRES_NEW transactions
 * to avoid HikariCP pool deadlocks and duplicate executions on crash/rollback.
 */
@Component
@Slf4j
public class DurableScheduleDispatcher {

    public static final int DEFAULT_BATCH_SIZE = 10;
    public static final long DEFAULT_LEASE_MS = 30_000L;
    public static final long DEFAULT_MISSED_GRACE_MS = 60_000L;
    public static final long DEFAULT_CATCH_UP_WINDOW_MS = 24L * 60L * 60L * 1000L;
    public static final int DEFAULT_MAX_CATCH_UP_FIRES = 10;

    private final WorkflowScheduleRepository scheduleRepository;
    private final ScheduleExecutionRepository scheduleExecutionRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkflowVersionRepository workflowVersionRepository;
    private final WorkflowService workflowService;
    private final CronScheduleCalculator cronCalculator;
    private final SchedulerMetrics metrics;
    private final TransactionTemplate requiresNewTx;

    @Value("${orynx.scheduler.instance-id:${HOSTNAME:orchestrator-scheduler-1}}")
    private String instanceId = "orchestrator-scheduler-1";

    @Value("${orynx.scheduler.batch-size:10}")
    private int batchSize = DEFAULT_BATCH_SIZE;

    @Value("${orynx.scheduler.lease-duration-ms:30000}")
    private long leaseDurationMs = DEFAULT_LEASE_MS;

    @Value("${orynx.scheduler.missed-grace-ms:60000}")
    private long missedGraceMs = DEFAULT_MISSED_GRACE_MS;

    @Value("${orynx.scheduler.catch-up-window-ms:86400000}")
    private long catchUpWindowMs = DEFAULT_CATCH_UP_WINDOW_MS;

    @Value("${orynx.scheduler.max-catch-up-fires:10}")
    private int maxCatchUpFires = DEFAULT_MAX_CATCH_UP_FIRES;

    @Autowired
    public DurableScheduleDispatcher(
            WorkflowScheduleRepository scheduleRepository,
            ScheduleExecutionRepository scheduleExecutionRepository,
            WorkflowRepository workflowRepository,
            WorkflowVersionRepository workflowVersionRepository,
            WorkflowService workflowService,
            CronScheduleCalculator cronCalculator,
            @Autowired(required = false) SchedulerMetrics metrics,
            PlatformTransactionManager transactionManager
    ) {
        this.scheduleRepository = scheduleRepository;
        this.scheduleExecutionRepository = scheduleExecutionRepository;
        this.workflowRepository = workflowRepository;
        this.workflowVersionRepository = workflowVersionRepository;
        this.workflowService = workflowService;
        this.cronCalculator = cronCalculator;
        this.metrics = metrics;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record ClaimedSchedule(Long scheduleId, String claimToken, Long generation, long scheduledFireAt) {}

    private record DispatchPlan(
            Long scheduleId,
            Long workflowId,
            Long userId,
            String cronExpression,
            String timezone,
            ScheduleVersionPolicy versionPolicy,
            Integer pinnedVersionNumber,
            ScheduleConcurrencyPolicy concurrencyPolicy,
            Long scheduleGeneration,
            boolean missedFireHandled,
            List<Instant> slotsToFire
    ) {}

    private record SlotReservation(
            Long scheduleExecutionId,
            Integer targetVersionNumber
    ) {}

    public int pollAndDispatchDueSchedules() {
        return pollAndDispatchDueSchedules(System.currentTimeMillis(), instanceId);
    }

    public int pollAndDispatchDueSchedules(long nowMs, String callerInstanceId) {
        if (metrics != null) {
            metrics.recordPoll();
        }
        List<ClaimedSchedule> claimed = claimDueSchedules(nowMs, callerInstanceId);
        int processed = 0;
        for (ClaimedSchedule item : claimed) {
            try {
                dispatchClaimedSchedule(item, nowMs, callerInstanceId);
                processed++;
            } catch (Exception ex) {
                log.error("Unexpected error dispatching claimed schedule {} (gen={}): {}",
                        item.scheduleId(), item.generation(), ex.getMessage(), ex);
            }
        }
        return processed;
    }

    public List<ClaimedSchedule> claimDueSchedules(long nowMs, String callerInstanceId) {
        List<ClaimedSchedule> result = requiresNewTx.execute(status -> {
            List<WorkflowSchedule> due = scheduleRepository.findDueAndClaimableForUpdateSkipLocked(nowMs, batchSize);
            if (due.isEmpty()) {
                return List.of();
            }
            return due.stream().map(s -> {
                if (s.getClaimExpiresAt() != null && s.getClaimExpiresAt() <= nowMs && metrics != null) {
                    metrics.recordReclaim();
                }
                String token = UUID.randomUUID().toString();
                s.setClaimedBy(callerInstanceId);
                s.setClaimToken(token);
                s.setClaimExpiresAt(nowMs + leaseDurationMs);
                scheduleRepository.save(s);
                if (metrics != null) {
                    metrics.recordClaim();
                }
                return new ClaimedSchedule(
                        s.getId(),
                        token,
                        s.getScheduleGeneration(),
                        s.getNextFireAt()
                );
            }).toList();
        });
        return result != null ? result : List.of();
    }

    public void dispatchClaimedSchedule(ClaimedSchedule claimed, long nowMs, String callerInstanceId) {
        // TX 1: Fence check, missed-fire evaluation, and slot planning (no nested TX!)
        DispatchPlan plan = requiresNewTx.execute(status -> {
            WorkflowSchedule schedule = scheduleRepository.findByIdForUpdate(claimed.scheduleId()).orElse(null);
            if (schedule == null) {
                return null;
            }
            if (!isFenceValid(schedule, claimed)) {
                log.warn("Fenced stale schedule dispatch for schedule {} (claimedGen={}, currentGen={})",
                        claimed.scheduleId(), claimed.generation(), schedule.getScheduleGeneration());
                return null;
            }

            long firstDueMs = schedule.getNextFireAt() != null ? schedule.getNextFireAt() : claimed.scheduledFireAt();
            long latenessMs = Math.max(0L, nowMs - firstDueMs);
            if (metrics != null) {
                metrics.recordLatenessMs(latenessMs);
            }

            Instant nowInstant = Instant.ofEpochMilli(nowMs);
            Instant firstDueInstant = Instant.ofEpochMilli(firstDueMs);
            boolean isMissed = latenessMs > missedGraceMs;

            if (isMissed && schedule.getMissedFirePolicy() == MissedFirePolicy.SKIP) {
                if (metrics != null) {
                    metrics.recordMissedFire();
                }
                recordTerminalAuditRow(schedule.getId(), schedule.getWorkflow().getId(),
                        schedule.getScheduleGeneration(), firstDueMs, nowMs, latenessMs,
                        ScheduleDispatchStatus.SKIPPED_MISSED, true, null, null, null, null, callerInstanceId);
                advanceAndClearClaim(schedule, nowInstant, nowMs);
                return null;
            }

            List<Instant> slotsToFire;
            if (isMissed && schedule.getMissedFirePolicy() == MissedFirePolicy.CATCH_UP_ONCE) {
                if (metrics != null) {
                    metrics.recordMissedFire();
                }
                Instant windowStart = Instant.ofEpochMilli(Math.max(0L, nowMs - catchUpWindowMs));
                Instant latest = cronCalculator.findLatestMissedFireInstant(
                        schedule.getCronExpression(), schedule.getTimezone(),
                        firstDueInstant, nowInstant, windowStart
                );
                if (latest == null) {
                    recordTerminalAuditRow(schedule.getId(), schedule.getWorkflow().getId(),
                            schedule.getScheduleGeneration(), firstDueMs, nowMs, latenessMs,
                            ScheduleDispatchStatus.SKIPPED_MISSED, true, null, null, null,
                            "Missed fire outside catch-up window", callerInstanceId);
                    advanceAndClearClaim(schedule, nowInstant, nowMs);
                    return null;
                }
                slotsToFire = List.of(latest);
            } else if (isMissed && schedule.getMissedFirePolicy() == MissedFirePolicy.CATCH_UP_ALL) {
                if (metrics != null) {
                    metrics.recordMissedFire();
                }
                Instant windowStart = Instant.ofEpochMilli(Math.max(0L, nowMs - catchUpWindowMs));
                slotsToFire = cronCalculator.collectMissedFireInstants(
                        schedule.getCronExpression(), schedule.getTimezone(),
                        firstDueInstant, nowInstant, windowStart, maxCatchUpFires
                );
                if (slotsToFire.isEmpty()) {
                    recordTerminalAuditRow(schedule.getId(), schedule.getWorkflow().getId(),
                            schedule.getScheduleGeneration(), firstDueMs, nowMs, latenessMs,
                            ScheduleDispatchStatus.SKIPPED_MISSED, true, null, null, null,
                            "Missed fires outside catch-up window", callerInstanceId);
                    advanceAndClearClaim(schedule, nowInstant, nowMs);
                    return null;
                }
            } else {
                slotsToFire = List.of(firstDueInstant);
            }

            return new DispatchPlan(
                    schedule.getId(),
                    schedule.getWorkflow().getId(),
                    schedule.getUserId(),
                    schedule.getCronExpression(),
                    schedule.getTimezone(),
                    schedule.getVersionPolicy(),
                    schedule.getPinnedVersionNumber(),
                    schedule.getConcurrencyPolicy(),
                    schedule.getScheduleGeneration(),
                    isMissed,
                    slotsToFire
            );
        });

        if (plan == null) {
            return;
        }

        Instant nowInstant = Instant.ofEpochMilli(nowMs);
        Instant lastProcessedSlot = plan.slotsToFire().get(0);
        Long lastSuccessfulFireAt = null;

        for (Instant slot : plan.slotsToFire()) {
            lastProcessedSlot = slot;
            boolean dispatched = dispatchSingleSlot(plan, claimed, slot.toEpochMilli(), nowMs, callerInstanceId);
            if (dispatched) {
                lastSuccessfulFireAt = slot.toEpochMilli();
            }
        }

        final Long finalLastFireAt = lastSuccessfulFireAt;
        final Instant anchor = lastProcessedSlot.isAfter(nowInstant) ? lastProcessedSlot : nowInstant;

        // TX 5: Re-verify fence and advance next_fire_at / release claim
        requiresNewTx.executeWithoutResult(status -> {
            WorkflowSchedule schedule = scheduleRepository.findByIdForUpdate(claimed.scheduleId()).orElse(null);
            if (schedule == null || !isFenceValid(schedule, claimed)) {
                log.warn("Skipped advancing schedule {} because fence changed during dispatch", claimed.scheduleId());
                return;
            }
            if (finalLastFireAt != null) {
                schedule.setLastFireAt(finalLastFireAt);
            }
            advanceAndClearClaim(schedule, anchor, nowMs);
        });
    }

    private boolean dispatchSingleSlot(
            DispatchPlan plan,
            ClaimedSchedule claimed,
            long fireAtMs,
            long nowMs,
            String callerInstanceId
    ) {
        String logicalKey = buildLogicalDispatchKey(plan.scheduleId(), fireAtMs);
        long latenessMs = Math.max(0L, nowMs - fireAtMs);

        // TX 2: Atomically reserve ScheduleExecution in CLAIMED status BEFORE calling startExecution
        SlotReservation reservation = requiresNewTx.execute(status -> {
            WorkflowSchedule current = scheduleRepository.findById(plan.scheduleId()).orElse(null);
            if (current == null || !isFenceValid(current, claimed)) {
                return null;
            }
            if (scheduleExecutionRepository.existsByLogicalDispatchKey(logicalKey)) {
                if (metrics != null) {
                    metrics.recordDuplicatePrevented();
                }
                log.info("Duplicate schedule dispatch prevented for logicalKey={}", logicalKey);
                return null;
            }

            Workflow freshWorkflow = workflowRepository.findById(plan.workflowId()).orElse(null);
            if (freshWorkflow == null) {
                recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                        fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.FAILED, plan.missedFireHandled(),
                        null, null, null, "Workflow " + plan.workflowId() + " not found", callerInstanceId);
                return null;
            }

            boolean forbidOverlap = plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                    || plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING;
            if (forbidOverlap
                    && (freshWorkflow.getStatus() == WorkflowStatus.RUNNING
                    || freshWorkflow.getStatus() == WorkflowStatus.PAUSED)) {
                if (metrics != null) {
                    metrics.recordConcurrencySkip();
                }
                recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                        fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.SKIPPED_CONCURRENCY, plan.missedFireHandled(),
                        null, null, null,
                        "Skipped due to concurrency policy " + plan.concurrencyPolicy()
                                + " (workflow status=" + freshWorkflow.getStatus() + ")",
                        callerInstanceId);
                return null;
            }

            Integer pinnedNum = null;
            Long pinnedVersionId = null;
            if (plan.versionPolicy() == ScheduleVersionPolicy.PINNED_VERSION) {
                if (plan.pinnedVersionNumber() == null) {
                    recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                            fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.FAILED, plan.missedFireHandled(),
                            null, null, null, "PINNED_VERSION schedule missing pinnedVersionNumber", callerInstanceId);
                    return null;
                }
                WorkflowVersion pinned = workflowVersionRepository
                        .findByWorkflowIdAndVersionNumber(plan.workflowId(), plan.pinnedVersionNumber())
                        .orElse(null);
                if (pinned == null) {
                    recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                            fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.FAILED, plan.missedFireHandled(),
                            null, null, null,
                            "Workflow " + plan.workflowId() + " version " + plan.pinnedVersionNumber() + " does not exist",
                            callerInstanceId);
                    return null;
                }
                pinnedNum = pinned.getVersionNumber();
                pinnedVersionId = pinned.getId();
            }

            try {
                ScheduleExecution claimedRow = ScheduleExecution.builder()
                        .scheduleId(plan.scheduleId())
                        .workflowId(plan.workflowId())
                        .resolvedVersionId(pinnedVersionId)
                        .resolvedVersionNumber(pinnedNum)
                        .scheduledFireAt(fireAtMs)
                        .logicalDispatchKey(logicalKey)
                        .scheduleGeneration(plan.scheduleGeneration())
                        .dispatchStatus(ScheduleDispatchStatus.CLAIMED)
                        .actualDispatchAt(nowMs)
                        .schedulerLatenessMs(latenessMs)
                        .missedFireHandled(plan.missedFireHandled())
                        .claimInstanceId(callerInstanceId)
                        .createdAt(nowMs)
                        .build();
                ScheduleExecution saved = scheduleExecutionRepository.saveAndFlush(claimedRow);
                return new SlotReservation(saved.getId(), pinnedNum);
            } catch (DataIntegrityViolationException dup) {
                if (metrics != null) {
                    metrics.recordDuplicatePrevented();
                }
                log.info("Unique constraint uk_sched_exec_logical_key prevented duplicate dispatch for {}", logicalKey);
                return null;
            }
        });

        if (reservation == null) {
            return false;
        }

        // TX 3: Start workflow execution in its own non-nested transaction
        // For CURRENT_VERSION_AT_FIRE_TIME, leave versionNumber=null so WorkflowService resolves latest under FOR UPDATE.
        WorkflowExecutionResponse execResp = null;
        Exception dispatchError = null;
        try {
            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
            startReq.setVersionNumber(reservation.targetVersionNumber());
            boolean forbidOverlap = plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                    || plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING;
            execResp = requiresNewTx.execute(tx ->
                    workflowService.startExecution(plan.workflowId(), startReq, plan.userId(), forbidOverlap)
            );
        } catch (Exception ex) {
            dispatchError = ex;
        }

        final WorkflowExecutionResponse finalExec = execResp;
        final Exception finalError = dispatchError;

        // TX 4: Finalize ScheduleExecution audit row
        Boolean succeeded = requiresNewTx.execute(tx -> {
            ScheduleExecution row = scheduleExecutionRepository.findById(reservation.scheduleExecutionId()).orElse(null);
            if (row == null) {
                return false;
            }
            if (finalError == null && finalExec != null) {
                row.setDispatchStatus(ScheduleDispatchStatus.DISPATCHED);
                row.setExecutionId(finalExec.getId());
                if (finalExec.getVersionId() != null) {
                    row.setResolvedVersionId(finalExec.getVersionId());
                }
                if (finalExec.getVersionNumber() != null) {
                    row.setResolvedVersionNumber(finalExec.getVersionNumber());
                }
                scheduleExecutionRepository.save(row);
                if (metrics != null) {
                    metrics.recordDispatchSuccess();
                }
                return true;
            }

            String msg = finalError != null && finalError.getMessage() != null
                    ? finalError.getMessage()
                    : (finalError != null ? finalError.getClass().getSimpleName() : "Unknown dispatch error");
            boolean isOverlapConflict = (plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                    || plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING)
                    && finalError instanceof IllegalStateException
                    && (msg.contains("already RUNNING") || msg.contains("PAUSED") || msg.contains("concurrent execution forbidden"));

            if (isOverlapConflict) {
                row.setDispatchStatus(ScheduleDispatchStatus.SKIPPED_CONCURRENCY);
                row.setFailureReason("Skipped due to concurrent execution: " + msg.substring(0, Math.min(msg.length(), 400)));
                scheduleExecutionRepository.save(row);
                if (metrics != null) {
                    metrics.recordConcurrencySkip();
                }
            } else {
                row.setDispatchStatus(ScheduleDispatchStatus.FAILED);
                row.setFailureReason(msg.substring(0, Math.min(msg.length(), 500)));
                scheduleExecutionRepository.save(row);
                if (metrics != null) {
                    metrics.recordDispatchFailure();
                }
                log.warn("Schedule {} failed to dispatch slot {}: {}", plan.scheduleId(), fireAtMs, row.getFailureReason());
            }
            return false;
        });

        return Boolean.TRUE.equals(succeeded);
    }

    private boolean isFenceValid(WorkflowSchedule schedule, ClaimedSchedule claimed) {
        return Boolean.TRUE.equals(schedule.getEnabled())
                && !Boolean.TRUE.equals(schedule.getPaused())
                && Objects.equals(claimed.claimToken(), schedule.getClaimToken())
                && Objects.equals(claimed.generation(), schedule.getScheduleGeneration());
    }

    private boolean recordTerminalAuditRow(
            Long scheduleId,
            Long workflowId,
            Long scheduleGeneration,
            long scheduledFireAt,
            long actualDispatchAt,
            long latenessMs,
            ScheduleDispatchStatus status,
            boolean missedFireHandled,
            Long executionId,
            Long resolvedVersionId,
            Integer resolvedVersionNumber,
            String failureReason,
            String callerInstanceId
    ) {
        String logicalKey = buildLogicalDispatchKey(scheduleId, scheduledFireAt);
        try {
            ScheduleExecution exec = ScheduleExecution.builder()
                    .scheduleId(scheduleId)
                    .workflowId(workflowId)
                    .executionId(executionId)
                    .resolvedVersionId(resolvedVersionId)
                    .resolvedVersionNumber(resolvedVersionNumber)
                    .scheduledFireAt(scheduledFireAt)
                    .logicalDispatchKey(logicalKey)
                    .scheduleGeneration(scheduleGeneration)
                    .dispatchStatus(status)
                    .actualDispatchAt(actualDispatchAt)
                    .schedulerLatenessMs(latenessMs)
                    .missedFireHandled(missedFireHandled)
                    .failureReason(failureReason)
                    .claimInstanceId(callerInstanceId)
                    .createdAt(actualDispatchAt)
                    .build();
            scheduleExecutionRepository.saveAndFlush(exec);
            return true;
        } catch (DataIntegrityViolationException dup) {
            if (metrics != null) {
                metrics.recordDuplicatePrevented();
            }
            log.info("Unique constraint uk_sched_exec_logical_key prevented duplicate dispatch for {}", logicalKey);
            return false;
        }
    }

    private void advanceAndClearClaim(WorkflowSchedule schedule, Instant afterAnchor, long nowMs) {
        Instant nextFire = cronCalculator.nextFireInstant(
                schedule.getCronExpression(), schedule.getTimezone(), afterAnchor
        );
        schedule.setNextFireAt(nextFire.toEpochMilli());
        schedule.setClaimedBy(null);
        schedule.setClaimToken(null);
        schedule.setClaimExpiresAt(null);
        schedule.setUpdatedAt(nowMs);
        scheduleRepository.save(schedule);
    }

    public static String buildLogicalDispatchKey(Long scheduleId, long scheduledFireAtMs) {
        return scheduleId + ":" + scheduledFireAtMs;
    }
}
