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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    private final ScheduleExecutionStore scheduleExecutionStore;
    private final WorkflowRepository workflowRepository;

    // Package-private for testing
    ScheduleExecutionStore getScheduleExecutionStore() {
        return scheduleExecutionStore;
    }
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
            ScheduleExecutionStore scheduleExecutionStore,
            WorkflowRepository workflowRepository,
            WorkflowVersionRepository workflowVersionRepository,
            WorkflowService workflowService,
            CronScheduleCalculator cronCalculator,
            @Autowired(required = false) SchedulerMetrics metrics,
            PlatformTransactionManager transactionManager
    ) {
        this.scheduleRepository = scheduleRepository;
        this.scheduleExecutionRepository = scheduleExecutionRepository;
        this.scheduleExecutionStore = scheduleExecutionStore;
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
            Integer targetVersionNumber,
            String dispatchClaimToken,
            Long dispatchLeaseUntil
    ) {}

    /**
     * Outcome of a single slot dispatch. {@code advance} is false while a retry is pending so the
     * schedule's next_fire_at stays on the uncompleted fire until a terminal outcome exists.
     */
    private record SlotResult(boolean advance, boolean dispatched) {
        static final SlotResult ADVANCE_TERMINAL = new SlotResult(true, false);
        static final SlotResult NO_ADVANCE_RETRY = new SlotResult(false, false);
        static final SlotResult NO_ADVANCE_OWNED = new SlotResult(false, false);
        static final SlotResult DISPATCHED = new SlotResult(true, true);
    }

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
        boolean retryPending = false;

        for (Instant slot : plan.slotsToFire()) {
            lastProcessedSlot = slot;
            SlotResult result = dispatchSingleSlot(plan, claimed, slot.toEpochMilli(), nowMs, callerInstanceId);
            if (result.dispatched()) {
                lastSuccessfulFireAt = slot.toEpochMilli();
            }
            if (!result.advance()) {
                retryPending = true;
            }
        }

        if (retryPending) {
            // Do not move next_fire_at past an uncompleted fire. Leave the schedule claim to
            // expire/reclaim; orphan recovery owns the schedule_execution retry lease.
            log.info("Schedule {} has a pending retry for an uncompleted fire; next_fire_at not advanced",
                    plan.scheduleId());
            return;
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

    private SlotResult dispatchSingleSlot(
            DispatchPlan plan,
            ClaimedSchedule claimed,
            long fireAtMs,
            long nowMs,
            String callerInstanceId
    ) {
        String logicalKey = buildLogicalDispatchKey(plan.scheduleId(), fireAtMs);
        long latenessMs = Math.max(0L, nowMs - fireAtMs);
        SlotResult[] earlyOutcome = {SlotResult.NO_ADVANCE_OWNED};

        // TX 2: Atomically reserve ScheduleExecution in CLAIMED status BEFORE calling startExecution
        // Set dispatchClaimToken and dispatchLeaseUntil for fenced recovery
        String dispatchToken = UUID.randomUUID().toString();
        long dispatchLeaseUntil = nowMs + leaseDurationMs;
        SlotReservation reservation = requiresNewTx.execute(status -> {
            WorkflowSchedule current = scheduleRepository.findById(plan.scheduleId()).orElse(null);
            if (current == null || !isFenceValid(current, claimed)) {
                earlyOutcome[0] = SlotResult.NO_ADVANCE_OWNED;
                return null;
            }
            if (scheduleExecutionRepository.existsByLogicalDispatchKey(logicalKey)) {
                if (metrics != null) {
                    metrics.recordDuplicatePrevented();
                }
                log.info("Duplicate schedule dispatch prevented for logicalKey={}", logicalKey);
                // Crash window: a previous worker may have finalized this slot but died before
                // advancing next_fire_at. A terminal reservation is safe to advance; a still-CLAIMED
                // row is owned by lease recovery and must block next_fire_at advancement.
                boolean terminal = scheduleExecutionRepository.findByLogicalDispatchKey(logicalKey)
                        .map(existing -> existing.getDispatchStatus() != ScheduleDispatchStatus.CLAIMED)
                        .orElse(false);
                earlyOutcome[0] = terminal ? SlotResult.ADVANCE_TERMINAL : SlotResult.NO_ADVANCE_RETRY;
                return null;
            }

            Workflow freshWorkflow = workflowRepository.findById(plan.workflowId()).orElse(null);
            if (freshWorkflow == null) {
                recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                        fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.FAILED, plan.missedFireHandled(),
                        null, null, null, "Workflow " + plan.workflowId() + " not found", callerInstanceId);
                earlyOutcome[0] = SlotResult.ADVANCE_TERMINAL;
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
                earlyOutcome[0] = SlotResult.ADVANCE_TERMINAL;
                return null;
            }

            Integer pinnedNum = null;
            Long pinnedVersionId = null;
            if (plan.versionPolicy() == ScheduleVersionPolicy.PINNED_VERSION) {
                if (plan.pinnedVersionNumber() == null) {
                    recordTerminalAuditRow(plan.scheduleId(), plan.workflowId(), plan.scheduleGeneration(),
                            fireAtMs, nowMs, latenessMs, ScheduleDispatchStatus.FAILED, plan.missedFireHandled(),
                            null, null, null, "PINNED_VERSION schedule missing pinnedVersionNumber", callerInstanceId);
                    earlyOutcome[0] = SlotResult.ADVANCE_TERMINAL;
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
                    earlyOutcome[0] = SlotResult.ADVANCE_TERMINAL;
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
                        .dispatchClaimToken(dispatchToken)
                        .dispatchLeaseUntil(dispatchLeaseUntil)
                        .attemptCount(0)
                        .maxAttempts(5)
                        .build();
                ScheduleExecution saved = scheduleExecutionRepository.saveAndFlush(claimedRow);
                return new SlotReservation(saved.getId(), pinnedNum, dispatchToken, dispatchLeaseUntil);
            } catch (DataIntegrityViolationException dup) {
                if (metrics != null) {
                    metrics.recordDuplicatePrevented();
                }
                log.info("Unique constraint uk_sched_exec_logical_key prevented duplicate dispatch for {}", logicalKey);
                boolean terminal = scheduleExecutionRepository.findByLogicalDispatchKey(logicalKey)
                        .map(existing -> existing.getDispatchStatus() != ScheduleDispatchStatus.CLAIMED)
                        .orElse(false);
                earlyOutcome[0] = terminal ? SlotResult.ADVANCE_TERMINAL : SlotResult.NO_ADVANCE_RETRY;
                return null;
            }
        });

        if (reservation == null) {
            return earlyOutcome[0];
        }

        // TX 3: Start workflow execution in its own non-nested transaction
        // Pass idempotency key and triggerSource for provenance
        String idempotencyKey = "schedule:" + plan.scheduleId() + ":" + fireAtMs;
        WorkflowExecutionResponse execResp = null;
        Exception dispatchError = null;
        try {
            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
            startReq.setVersionNumber(reservation.targetVersionNumber());
            // Add _trigger metadata for provenance if not present
            Map<String, Object> triggerMeta = new LinkedHashMap<>();
            triggerMeta.put("source", "SCHEDULE");
            triggerMeta.put("triggerId", plan.scheduleId());
            triggerMeta.put("externalId", String.valueOf(fireAtMs));
            startReq.setInput(Map.of("_trigger", triggerMeta));

            boolean forbidOverlap = plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                    || plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING;
            execResp = requiresNewTx.execute(tx ->
                    workflowService.startTriggeredExecution(
                            plan.workflowId(),
                            startReq,
                            plan.userId(),
                            forbidOverlap,
                            idempotencyKey,
                            "SCHEDULE"
                    )
            );
        } catch (Exception ex) {
            dispatchError = ex;
        }

        final WorkflowExecutionResponse finalExec = execResp;
        final Exception finalError = dispatchError;

        // TX 4: Finalize ScheduleExecution audit row using FENCED conditional update
        // Only succeeds if dispatch_status='CLAIMED' AND dispatch_claim_token matches
        if (finalError == null && finalExec != null) {
            boolean finalized = scheduleExecutionStore.fenceFinalize(
                    reservation.scheduleExecutionId(),
                    reservation.dispatchClaimToken(),
                    ScheduleDispatchStatus.DISPATCHED,
                    finalExec.getId(),
                    null
            );
            if (finalized) {
                if (metrics != null) {
                    metrics.recordDispatchSuccess();
                }
                return SlotResult.DISPATCHED;
            }
            log.warn("Fenced finalize lost for scheduleExecutionId={} token={}; another worker may have recovered",
                    reservation.scheduleExecutionId(), reservation.dispatchClaimToken());
            return SlotResult.NO_ADVANCE_OWNED;
        }

        String msg = finalError != null && finalError.getMessage() != null
                ? finalError.getMessage()
                : (finalError != null ? finalError.getClass().getSimpleName() : "Unknown dispatch error");
        boolean isOverlapConflict = (plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                || plan.concurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING)
                && finalError instanceof IllegalStateException
                && (msg.contains("already RUNNING") || msg.contains("PAUSED") || msg.contains("concurrent execution forbidden"));

        int currentAttempt = 1; // attemptCount was 0, this is first failure
        if (isOverlapConflict) {
            // Overlap conflicts are terminal for this slot; mark SKIPPED_CONCURRENCY and advance next fire
            boolean fenced = scheduleExecutionStore.fenceFinalize(
                    reservation.scheduleExecutionId(),
                    reservation.dispatchClaimToken(),
                    ScheduleDispatchStatus.SKIPPED_CONCURRENCY,
                    null,
                    "Skipped due to concurrent execution: " + msg.substring(0, Math.min(msg.length(), 400))
            );
            if (!fenced) {
                log.warn("Fenced finalize (SKIPPED_CONCURRENCY) lost for scheduleExecutionId={}",
                        reservation.scheduleExecutionId());
                return SlotResult.NO_ADVANCE_OWNED;
            }
            if (metrics != null) {
                metrics.recordConcurrencySkip();
            }
            return SlotResult.ADVANCE_TERMINAL;
        }

        // Transient failure: keep the reservation CLAIMED and retry under a fenced lease instead of
        // terminally failing the fire. next_fire_at must not advance until a terminal outcome.
        int maxAttempts = 5;
        if (currentAttempt < maxAttempts) {
            long delayMs = Math.min(60_000L, 2_000L << Math.min(currentAttempt - 1, 5));
            boolean fenced = scheduleExecutionStore.fenceRetry(
                    reservation.scheduleExecutionId(),
                    reservation.dispatchClaimToken(),
                    currentAttempt,
                    nowMs + leaseDurationMs + delayMs,
                    msg.substring(0, Math.min(msg.length(), 500))
            );
            if (fenced) {
                if (metrics != null) {
                    metrics.recordDispatchFailure();
                }
                log.warn("Schedule {} transient dispatch failure for slot {}; retry scheduled: {}",
                        plan.scheduleId(), fireAtMs, msg);
                return SlotResult.NO_ADVANCE_RETRY;
            }
            log.warn("Fenced retry lost for scheduleExecutionId={}", reservation.scheduleExecutionId());
            return SlotResult.NO_ADVANCE_OWNED;
        }

        boolean fenced = scheduleExecutionStore.fenceFail(
                reservation.scheduleExecutionId(),
                reservation.dispatchClaimToken(),
                currentAttempt,
                msg.substring(0, Math.min(msg.length(), 500))
        );
        if (!fenced) {
            log.warn("Fenced fail lost for scheduleExecutionId={}", reservation.scheduleExecutionId());
            return SlotResult.NO_ADVANCE_OWNED;
        }
        if (metrics != null) {
            metrics.recordDispatchFailure();
        }
        log.warn("Schedule {} exhausted dispatch attempts for slot {}: {}", plan.scheduleId(), fireAtMs, msg);
        return SlotResult.ADVANCE_TERMINAL;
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
        // A terminal audit row may already exist when a worker finalized the reservation but
        // crashed before advancing next_fire_at. Avoid a duplicate INSERT: on PostgreSQL a
        // unique violation aborts the surrounding transaction, which would also prevent the
        // next_fire_at advancement that recovers the wedge.
        if (scheduleExecutionRepository.existsByLogicalDispatchKey(logicalKey)) {
            if (metrics != null) {
                metrics.recordDuplicatePrevented();
            }
            log.info("Terminal audit row already exists for logicalKey={}; skipping duplicate", logicalKey);
            return false;
        }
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

    /**
     * Recovers orphaned schedule dispatches where the dispatcher crashed after claiming
     * a slot but before completing dispatch. Only recovers rows where the dispatch lease
     * has expired (or was never set).
     *
     * @param nowMs current time in epoch millis
     * @param workerId identifier for this recovery worker
     * @return number of recovered and processed slots
     */
    public int recoverOrphanedDispatches(long nowMs, String workerId) {
        int recoveredCount = 0;
        int batchSize = 10;
        long leaseMs = leaseDurationMs;
        int maxAttempts = 5;

        while (true) {
            List<ScheduleExecutionStore.RecoveredExecution> recovered =
                    scheduleExecutionStore.recoverExpiredClaims(nowMs, workerId, batchSize, leaseMs, maxAttempts);
            if (recovered.isEmpty()) {
                break;
            }

            for (ScheduleExecutionStore.RecoveredExecution rec : recovered) {
                // Check if the recovery marked it as FAILED (exhausted attempts)
                if (rec.attemptCount() >= rec.maxAttempts()) {
                    // Attempt exhausted - advance next_fire_at if this was the current fire
                    if (rec.scheduledFireAt() != null) {
                        Instant nextFire = cronCalculator.nextFireInstant(
                                getScheduleCronExpression(rec.scheduleId()),
                                getScheduleTimezone(rec.scheduleId()),
                                Instant.ofEpochMilli(rec.scheduledFireAt())
                        );
                        scheduleExecutionStore.advanceNextFireIfCurrent(
                                rec.scheduleId(), rec.scheduledFireAt(), nextFire.toEpochMilli(), nowMs
                        );
                    }
                    continue;
                }

                // Load schedule and workflow for dispatch
                WorkflowSchedule schedule = scheduleRepository.findById(rec.scheduleId()).orElse(null);
                if (schedule == null) {
                    // Schedule deleted - mark FAILED; no cron metadata remains to advance next fire
                    scheduleExecutionStore.fenceFail(
                            rec.id(),
                            rec.dispatchClaimToken(),
                            rec.attemptCount(),
                            "Schedule " + rec.scheduleId() + " not found"
                    );
                    continue;
                }

                Workflow workflow = workflowRepository.findById(rec.workflowId()).orElse(null);
                if (workflow == null) {
                    // Workflow deleted - mark FAILED and advance next fire
                    scheduleExecutionStore.fenceFail(
                            rec.id(),
                            rec.dispatchClaimToken(),
                            rec.attemptCount(),
                            "Workflow " + rec.workflowId() + " not found"
                    );
                    if (rec.scheduledFireAt() != null) {
                        Instant nextFire = cronCalculator.nextFireInstant(
                                getScheduleCronExpression(rec.scheduleId()),
                                getScheduleTimezone(rec.scheduleId()),
                                Instant.ofEpochMilli(rec.scheduledFireAt())
                        );
                        scheduleExecutionStore.advanceNextFireIfCurrent(
                                rec.scheduleId(), rec.scheduledFireAt(), nextFire.toEpochMilli(), nowMs
                        );
                    }
                    continue;
                }

                // Dispatch the recovered execution with idempotency key and provenance
                String idempotencyKey = "schedule:" + rec.scheduleId() + ":" + rec.scheduledFireAt();
                StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
                startReq.setVersionNumber(rec.resolvedVersionNumber()); // null means current-version-at-fire-time

                Map<String, Object> triggerMeta = new LinkedHashMap<>();
                triggerMeta.put("source", "SCHEDULE");
                triggerMeta.put("triggerId", rec.scheduleId());
                triggerMeta.put("externalId", String.valueOf(rec.scheduledFireAt()));
                startReq.setInput(Map.of("_trigger", triggerMeta));

                boolean forbidOverlap = schedule.getConcurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                        || schedule.getConcurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING;

                try {
                    WorkflowExecutionResponse execResp = workflowService.startTriggeredExecution(
                            rec.workflowId(),
                            startReq,
                            schedule.getUserId(),
                            forbidOverlap,
                            idempotencyKey,
                            "SCHEDULE"
                    );

                    // Success - fence finalize and advance next fire
                    boolean fenced = scheduleExecutionStore.fenceFinalize(
                            rec.id(),
                            rec.dispatchClaimToken(),
                            ScheduleDispatchStatus.DISPATCHED,
                            execResp.getId(),
                            null
                    );
                    if (fenced) {
                        if (metrics != null) {
                            metrics.recordDispatchSuccess();
                        }
                        // Advance next fire
                        if (rec.scheduledFireAt() != null) {
                            Instant nextFire = cronCalculator.nextFireInstant(
                                    schedule.getCronExpression(),
                                    schedule.getTimezone(),
                                    Instant.ofEpochMilli(rec.scheduledFireAt())
                            );
                            scheduleExecutionStore.advanceNextFireIfCurrent(
                                    rec.scheduleId(), rec.scheduledFireAt(), nextFire.toEpochMilli(), nowMs
                            );
                        }
                        recoveredCount++;
                    } else {
                        log.warn("Fenced finalize lost during recovery for scheduleExecutionId={}", rec.id());
                    }

                } catch (Exception ex) {
                    // recoverExpiredClaims already incremented attempt_count for this claim
                    int nextAttempt = rec.attemptCount();
                    String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();

                    boolean isOverlapConflict = (forbidOverlap)
                            && ex instanceof IllegalStateException
                            && (msg.contains("already RUNNING") || msg.contains("PAUSED") || msg.contains("concurrent execution forbidden"));

                    if (isOverlapConflict) {
                        // Overlap conflict is terminal - mark SKIPPED_CONCURRENCY and advance
                        boolean fenced = scheduleExecutionStore.fenceFinalize(
                                rec.id(),
                                rec.dispatchClaimToken(),
                                ScheduleDispatchStatus.SKIPPED_CONCURRENCY,
                                null,
                                "Skipped due to concurrent execution: " + msg.substring(0, Math.min(msg.length(), 400))
                        );
                        if (fenced) {
                            if (metrics != null) {
                                metrics.recordConcurrencySkip();
                            }
                            if (rec.scheduledFireAt() != null) {
                                Instant nextFire = cronCalculator.nextFireInstant(
                                        schedule.getCronExpression(),
                                        schedule.getTimezone(),
                                        Instant.ofEpochMilli(rec.scheduledFireAt())
                                );
                                scheduleExecutionStore.advanceNextFireIfCurrent(
                                        rec.scheduleId(), rec.scheduledFireAt(), nextFire.toEpochMilli(), nowMs
                                );
                            }
                        }
                    } else if (nextAttempt >= rec.maxAttempts()) {
                        // Exhausted retries - mark FAILED and advance
                        boolean fenced = scheduleExecutionStore.fenceFail(
                                rec.id(),
                                rec.dispatchClaimToken(),
                                nextAttempt,
                                msg.substring(0, Math.min(msg.length(), 500))
                        );
                        if (fenced) {
                            if (metrics != null) {
                                metrics.recordDispatchFailure();
                            }
                            if (rec.scheduledFireAt() != null) {
                                Instant nextFire = cronCalculator.nextFireInstant(
                                        schedule.getCronExpression(),
                                        schedule.getTimezone(),
                                        Instant.ofEpochMilli(rec.scheduledFireAt())
                                );
                                scheduleExecutionStore.advanceNextFireIfCurrent(
                                        rec.scheduleId(), rec.scheduledFireAt(), nextFire.toEpochMilli(), nowMs
                                );
                            }
                        }
                    } else {
                        // Transient failure - schedule retry with exponential backoff
                        long delayMs = computeBackoffMs(nextAttempt);
                        long newLeaseUntil = nowMs + leaseMs + delayMs;
                        boolean fenced = scheduleExecutionStore.fenceRetry(
                                rec.id(),
                                rec.dispatchClaimToken(),
                                nextAttempt,
                                newLeaseUntil,
                                msg
                        );
                        if (!fenced) {
                            log.warn("Fenced retry lost during recovery for scheduleExecutionId={}", rec.id());
                        }
                    }
                }
            }
        }
        return recoveredCount;
    }

    private String getScheduleCronExpression(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .map(WorkflowSchedule::getCronExpression)
                .orElse("0 0 * * * ?");
    }

    private String getScheduleTimezone(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .map(WorkflowSchedule::getTimezone)
                .orElse("UTC");
    }

    long computeBackoffMs(int failedAttempt) {
        int exponent = Math.max(0, Math.min(failedAttempt - 1, 10));
        long scaled = 2_000L * (1L << exponent); // baseBackoffMs = 2000
        long maxBackoffMs = 60_000L;
        if (scaled < 0L || scaled > maxBackoffMs) {
            return maxBackoffMs;
        }
        return scaled;
    }

    /**
     * Advance next_fire_at without clearing claim fields (claim_token, claimed_by, claim_expires_at).
     * The claim fields are managed separately by the schedule claim fence.
     */
    private void advanceNextFireIfCurrent(WorkflowSchedule schedule, Instant afterAnchor, long nowMs) {
        Instant nextFire = cronCalculator.nextFireInstant(
                schedule.getCronExpression(), schedule.getTimezone(), afterAnchor
        );
        schedule.setNextFireAt(nextFire.toEpochMilli());
        // Do NOT clear claim fields here - they are managed by the schedule claim fence
        schedule.setUpdatedAt(nowMs);
        scheduleRepository.save(schedule);
    }
}
