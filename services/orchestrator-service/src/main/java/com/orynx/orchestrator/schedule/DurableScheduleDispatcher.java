package com.orynx.orchestrator.schedule;

import com.orynx.orchestrator.workflow.Workflow;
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
 * schedule generation + claim token fencing, and unique logical_dispatch_key idempotency.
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
            WorkflowVersionRepository workflowVersionRepository,
            WorkflowService workflowService,
            CronScheduleCalculator cronCalculator,
            @Autowired(required = false) SchedulerMetrics metrics,
            PlatformTransactionManager transactionManager
    ) {
        this.scheduleRepository = scheduleRepository;
        this.scheduleExecutionRepository = scheduleExecutionRepository;
        this.workflowVersionRepository = workflowVersionRepository;
        this.workflowService = workflowService;
        this.cronCalculator = cronCalculator;
        this.metrics = metrics;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record ClaimedSchedule(Long scheduleId, String claimToken, Long generation, long scheduledFireAt) {}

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
        requiresNewTx.executeWithoutResult(status -> {
            WorkflowSchedule schedule = scheduleRepository.findByIdForUpdate(claimed.scheduleId()).orElse(null);
            if (schedule == null) {
                return;
            }
            // Fence check: reject stale claim token, modified generation, or disabled/paused state
            if (!Boolean.TRUE.equals(schedule.getEnabled())
                    || Boolean.TRUE.equals(schedule.getPaused())
                    || !Objects.equals(claimed.claimToken(), schedule.getClaimToken())
                    || !Objects.equals(claimed.generation(), schedule.getScheduleGeneration())) {
                log.warn("Fenced stale schedule dispatch for schedule {} (claimedGen={}, currentGen={})",
                        claimed.scheduleId(), claimed.generation(), schedule.getScheduleGeneration());
                return;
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
                recordScheduleExecutionSafe(schedule, firstDueMs, nowMs, latenessMs,
                        ScheduleDispatchStatus.SKIPPED_MISSED, true, null, null, null, null, callerInstanceId);
                advanceAndClearClaim(schedule, nowInstant, nowMs);
                return;
            }

            List<Instant> slotsToFire;
            if (isMissed && schedule.getMissedFirePolicy() == MissedFirePolicy.CATCH_UP_ONCE) {
                if (metrics != null) {
                    metrics.recordMissedFire();
                }
                Instant windowStart = Instant.ofEpochMilli(Math.max(0L, nowMs - catchUpWindowMs));
                List<Instant> allMissed = cronCalculator.collectMissedFireInstants(
                        schedule.getCronExpression(), schedule.getTimezone(),
                        firstDueInstant, nowInstant, windowStart, maxCatchUpFires
                );
                slotsToFire = allMissed.isEmpty() ? List.of(firstDueInstant) : List.of(allMissed.get(allMissed.size() - 1));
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
                    slotsToFire = List.of(firstDueInstant);
                }
            } else {
                slotsToFire = List.of(firstDueInstant);
            }

            Instant lastProcessedSlot = firstDueInstant;
            for (Instant slot : slotsToFire) {
                lastProcessedSlot = slot;
                dispatchSingleSlot(schedule, slot.toEpochMilli(), nowMs, isMissed, callerInstanceId);
            }

            Instant anchor = lastProcessedSlot.isAfter(nowInstant) ? lastProcessedSlot : nowInstant;
            advanceAndClearClaim(schedule, anchor, nowMs);
        });
    }

    private void dispatchSingleSlot(
            WorkflowSchedule schedule,
            long fireAtMs,
            long nowMs,
            boolean missedFireHandled,
            String callerInstanceId
    ) {
        String logicalKey = buildLogicalDispatchKey(schedule.getId(), fireAtMs);
        if (scheduleExecutionRepository.existsByLogicalDispatchKey(logicalKey)) {
            if (metrics != null) {
                metrics.recordDuplicatePrevented();
            }
            log.info("Duplicate schedule dispatch prevented for logicalKey={}", logicalKey);
            return;
        }

        Workflow workflow = schedule.getWorkflow();
        long latenessMs = Math.max(0L, nowMs - fireAtMs);

        if ((schedule.getConcurrencyPolicy() == ScheduleConcurrencyPolicy.FORBID_OVERLAPPING
                || schedule.getConcurrencyPolicy() == ScheduleConcurrencyPolicy.SKIP_IF_RUNNING)
                && (workflow.getStatus() == WorkflowStatus.RUNNING || workflow.getStatus() == WorkflowStatus.PAUSED)) {
            if (metrics != null) {
                metrics.recordConcurrencySkip();
            }
            recordScheduleExecutionSafe(schedule, fireAtMs, nowMs, latenessMs,
                    ScheduleDispatchStatus.SKIPPED_CONCURRENCY, missedFireHandled,
                    null, null, null,
                    "Skipped due to concurrency policy " + schedule.getConcurrencyPolicy()
                            + " (workflow status=" + workflow.getStatus() + ")",
                    callerInstanceId);
            return;
        }

        try {
            Integer targetVersionNum = resolveTargetVersionNumber(schedule, workflow);
            WorkflowVersion resolvedVersion = workflowVersionRepository
                    .findByWorkflowIdAndVersionNumber(workflow.getId(), targetVersionNum)
                    .orElseThrow(() -> new IllegalStateException(
                            "Workflow " + workflow.getId() + " version " + targetVersionNum + " does not exist"
                    ));

            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
            startReq.setVersionNumber(resolvedVersion.getVersionNumber());
            WorkflowExecutionResponse execResp = requiresNewTx.execute(tx ->
                    workflowService.startExecution(workflow.getId(), startReq, schedule.getUserId())
            );

            boolean recorded = recordScheduleExecutionSafe(schedule, fireAtMs, nowMs, latenessMs,
                    ScheduleDispatchStatus.DISPATCHED, missedFireHandled,
                    execResp.getId(), resolvedVersion.getId(), resolvedVersion.getVersionNumber(),
                    null, callerInstanceId);
            if (recorded) {
                schedule.setLastFireAt(fireAtMs);
                if (metrics != null) {
                    metrics.recordDispatchSuccess();
                }
            }
        } catch (Exception ex) {
            if (metrics != null) {
                metrics.recordDispatchFailure();
            }
            String reason = ex.getMessage() != null
                    ? ex.getMessage().substring(0, Math.min(ex.getMessage().length(), 500))
                    : ex.getClass().getSimpleName();
            recordScheduleExecutionSafe(schedule, fireAtMs, nowMs, latenessMs,
                    ScheduleDispatchStatus.FAILED, missedFireHandled,
                    null, null, null, reason, callerInstanceId);
            log.warn("Schedule {} failed to dispatch slot {}: {}", schedule.getId(), fireAtMs, reason);
        }
    }

    private Integer resolveTargetVersionNumber(WorkflowSchedule schedule, Workflow workflow) {
        if (schedule.getVersionPolicy() == ScheduleVersionPolicy.PINNED_VERSION) {
            if (schedule.getPinnedVersionNumber() == null) {
                throw new IllegalStateException("PINNED_VERSION schedule missing pinnedVersionNumber");
            }
            return schedule.getPinnedVersionNumber();
        }
        return workflow.getCurrentVersion() != null ? workflow.getCurrentVersion() : 1;
    }

    private boolean recordScheduleExecutionSafe(
            WorkflowSchedule schedule,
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
        String logicalKey = buildLogicalDispatchKey(schedule.getId(), scheduledFireAt);
        try {
            ScheduleExecution exec = ScheduleExecution.builder()
                    .scheduleId(schedule.getId())
                    .workflowId(schedule.getWorkflow().getId())
                    .executionId(executionId)
                    .resolvedVersionId(resolvedVersionId)
                    .resolvedVersionNumber(resolvedVersionNumber)
                    .scheduledFireAt(scheduledFireAt)
                    .logicalDispatchKey(logicalKey)
                    .scheduleGeneration(schedule.getScheduleGeneration())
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
