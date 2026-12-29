package com.orynx.orchestrator.agent.org;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionTaskNode;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import jakarta.persistence.OptimisticLockException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Phase 4B: Durable, transaction-safe Mission Governance, Versioning & Lifecycle Control.
 * PostgreSQL (via Flyway V22 + Spring Data JPA + @Version optimistic locking) is the sole
 * authoritative source of mission state, immutable plan versions, approvals, and audit history.
 */
@Service
@Slf4j
public class MissionLifecycleService {

    private static final long DEFAULT_APPROVAL_TTL_SECONDS = 3_600L;
    private static final int MAX_SYNC_OPTIMISTIC_RETRIES = 3;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public enum WorkflowSyncOutcome {
        UPDATED,
        IDEMPOTENT_NOOP,
        IGNORED_STALE_GENERATION,
        IGNORED_TERMINAL_STATE,
        IGNORED_TRANSITION_NOT_ALLOWED,
        MISSION_NOT_FOUND
    }

    private static final Set<MissionLifecycleState> SYNC_RUNNING_ALLOWED_FROM = EnumSet.of(
            MissionLifecycleState.PLANNED,
            MissionLifecycleState.APPROVED,
            MissionLifecycleState.PROVISIONING,
            MissionLifecycleState.READY,
            MissionLifecycleState.PAUSED,
            MissionLifecycleState.BLOCKED,
            MissionLifecycleState.FAILED
    );

    private static final Set<MissionLifecycleState> SYNC_PAUSED_ALLOWED_FROM = EnumSet.of(
            MissionLifecycleState.APPROVED,
            MissionLifecycleState.READY,
            MissionLifecycleState.RUNNING
    );

    private static final Map<MissionLifecycleState, Set<MissionLifecycleState>> ALLOWED_TRANSITIONS = Map.ofEntries(
            Map.entry(MissionLifecycleState.DRAFT, EnumSet.of(MissionLifecycleState.PLANNED, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.PLANNED, EnumSet.of(MissionLifecycleState.AWAITING_APPROVAL, MissionLifecycleState.APPROVED, MissionLifecycleState.PROVISIONING, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.AWAITING_APPROVAL, EnumSet.of(MissionLifecycleState.APPROVED, MissionLifecycleState.PLANNED, MissionLifecycleState.BLOCKED, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.APPROVED, EnumSet.of(MissionLifecycleState.PROVISIONING, MissionLifecycleState.READY, MissionLifecycleState.PLANNED, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.PROVISIONING, EnumSet.of(MissionLifecycleState.READY, MissionLifecycleState.FAILED, MissionLifecycleState.BLOCKED, MissionLifecycleState.CANCELLED)),
            Map.entry(MissionLifecycleState.READY, EnumSet.of(MissionLifecycleState.RUNNING, MissionLifecycleState.PLANNED, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.RUNNING, EnumSet.of(MissionLifecycleState.PAUSED, MissionLifecycleState.BLOCKED, MissionLifecycleState.COMPLETED, MissionLifecycleState.FAILED, MissionLifecycleState.CANCELLED)),
            Map.entry(MissionLifecycleState.PAUSED, EnumSet.of(MissionLifecycleState.RUNNING, MissionLifecycleState.CANCELLED, MissionLifecycleState.EXPIRED)),
            Map.entry(MissionLifecycleState.BLOCKED, EnumSet.of(MissionLifecycleState.AWAITING_APPROVAL, MissionLifecycleState.APPROVED, MissionLifecycleState.RUNNING, MissionLifecycleState.FAILED, MissionLifecycleState.CANCELLED)),
            Map.entry(MissionLifecycleState.FAILED, EnumSet.of(MissionLifecycleState.PLANNED, MissionLifecycleState.READY, MissionLifecycleState.RUNNING, MissionLifecycleState.CANCELLED)),
            Map.entry(MissionLifecycleState.COMPLETED, EnumSet.noneOf(MissionLifecycleState.class)),
            Map.entry(MissionLifecycleState.CANCELLED, EnumSet.noneOf(MissionLifecycleState.class)),
            Map.entry(MissionLifecycleState.EXPIRED, EnumSet.noneOf(MissionLifecycleState.class))
    );

    private final MissionEntityRepository missionRepo;
    private final MissionPlanVersionRepository versionRepo;
    private final MissionApprovalRepository approvalRepo;
    private final MissionAuditEventRepository auditRepo;
    private final WorkflowEventRecorder workflowEventRecorder;

    @Autowired(required = false)
    private com.orynx.orchestrator.enterprise.EnterpriseService enterpriseService;

    @Autowired
    public MissionLifecycleService(
            MissionEntityRepository missionRepo,
            MissionPlanVersionRepository versionRepo,
            MissionApprovalRepository approvalRepo,
            MissionAuditEventRepository auditRepo,
            @Autowired(required = false) WorkflowEventRecorder workflowEventRecorder
    ) {
        this.missionRepo = missionRepo;
        this.versionRepo = versionRepo;
        this.approvalRepo = approvalRepo;
        this.auditRepo = auditRepo;
        this.workflowEventRecorder = workflowEventRecorder;
    }

    @Transactional
    public MissionStateResponse registerPlannedMission(Long userId, MissionOrganizationPlan plan, Long workflowId, String correlationId) {
        return registerPlannedMission(userId, plan, workflowId, correlationId, null);
    }

    @Transactional
    public MissionStateResponse registerPlannedMission(Long userId, MissionOrganizationPlan plan, Long workflowId, String correlationId, Long orgRefId) {
        requireUserId(userId);
        if (plan == null || plan.missionId() == null || plan.missionId().isBlank()) {
            throw new AgentValidationException("Mission plan with missionId is required");
        }
        if (enterpriseService != null && orgRefId != null) {
            enterpriseService.verifyOrgAccess(userId, orgRefId, true);
        }
        long now = System.currentTimeMillis();
        Optional<MissionEntity> existingOpt = missionRepo.findByMissionId(plan.missionId());
        MissionEntity mission;
        if (existingOpt.isPresent()) {
            mission = existingOpt.get();
            requireOwner(mission, userId);
            if (mission.getOrgRefId() != null && orgRefId != null && !Objects.equals(mission.getOrgRefId(), orgRefId)) {
                throw new UnauthorizedException("Mission organization mismatch for missionId=" + mission.getMissionId());
            }
            if (workflowId != null) {
                mission.setWorkflowId(workflowId);
                mission.setUpdatedAt(now);
                mission = missionRepo.save(mission);
            }
        } else {
            mission = missionRepo.save(MissionEntity.builder()
                    .missionId(plan.missionId())
                    .userId(userId)
                    .orgRefId(orgRefId)
                    .workflowId(workflowId)
                    .state(MissionLifecycleState.DRAFT)
                    .currentPlanVersion(0)
                    .generation(1L)
                    .lastReason("Mission initialized")
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }

        if (versionRepo.findByMissionRefIdOrderByVersionNumberAsc(mission.getId()).isEmpty()) {
            int v = 1;
            String hash = computePlanHash(plan);
            versionRepo.save(MissionPlanVersionEntity.builder()
                    .missionRefId(mission.getId())
                    .missionId(mission.getMissionId())
                    .workflowId(mission.getWorkflowId())
                    .versionNumber(v)
                    .planJson(serializePlan(plan))
                    .planHash(hash)
                    .reason("Initial mission plan")
                    .createdByUserId(userId)
                    .createdAt(now)
                    .approved(false)
                    .rolledBack(false)
                    .build());
            mission.setCurrentPlanVersion(v);
            boolean needsApproval = plan.approvalCheckpoints() != null && !plan.approvalCheckpoints().isEmpty();
            MissionLifecycleState from = mission.getState();
            if (from == MissionLifecycleState.DRAFT) {
                mission.setState(MissionLifecycleState.PLANNED);
                appendAudit(mission, userId, "MISSION_PLANNED", from, MissionLifecycleState.PLANNED, "Initial plan v1 created", correlationId);
                if (needsApproval) {
                    mission.setState(MissionLifecycleState.AWAITING_APPROVAL);
                    appendAudit(mission, userId, "APPROVAL_REQUESTED", MissionLifecycleState.PLANNED, MissionLifecycleState.AWAITING_APPROVAL,
                            "Plan requires human approval checkpoints", correlationId);
                }
            }
            mission.setLastReason("Initial plan v1 created");
            mission.setUpdatedAt(now);
            mission = missionRepo.save(mission);
        }
        return toResponse(mission);
    }

    @Transactional(readOnly = true)
    public List<MissionStateResponse> listMissions(Long userId, String orgKey) {
        requireUserId(userId);
        List<MissionEntity> rows;
        if (enterpriseService != null) {
            var scope = enterpriseService.resolveListScope(userId, orgKey);
            if (scope.filterByOrgs()) {
                rows = scope.orgRefIds().isEmpty()
                        ? List.of()
                        : missionRepo.findByUserIdAndOrgRefIdInOrderByCreatedAtDescIdDesc(userId, scope.orgRefIds());
            } else {
                rows = missionRepo.findByUserIdOrderByCreatedAtDescIdDesc(userId);
            }
        } else {
            rows = missionRepo.findByUserIdOrderByCreatedAtDescIdDesc(userId);
        }
        return rows.stream().map(MissionLifecycleService::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public MissionStateResponse getState(Long userId, String missionId) {
        return toResponse(requireMission(userId, missionId));
    }

    @Transactional(readOnly = true)
    public List<PlanVersionSnapshot> listVersions(Long userId, String missionId) {
        MissionEntity mission = requireMission(userId, missionId);
        return versionRepo.findByMissionRefIdOrderByVersionNumberAsc(mission.getId()).stream()
                .map(this::toSnapshot)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<MissionAuditEntry> listAudit(Long userId, String missionId) {
        MissionEntity mission = requireMission(userId, missionId);
        return auditRepo.findByMissionRefIdOrderByCreatedAtAscIdAsc(mission.getId()).stream()
                .map(this::toAuditEntry)
                .toList();
    }

    @Transactional
    public MissionStateResponse transition(Long userId, String missionId, MissionLifecycleState target, String eventType, String reason, String correlationId) {
        MissionEntity mission = requireMission(userId, missionId);
        MissionLifecycleState from = mission.getState();
        if (from == target && (target == MissionLifecycleState.PAUSED || target == MissionLifecycleState.CANCELLED)) {
            return toResponse(mission);
        }
        if (from.isTerminal()) {
            throw new IllegalStateException("Cannot transition terminal mission from " + from + " to " + target);
        }
        Set<MissionLifecycleState> allowed = ALLOWED_TRANSITIONS.getOrDefault(from, Set.of());
        if (!allowed.contains(target)) {
            throw new IllegalStateException("Invalid mission transition: " + from + " -> " + target);
        }
        mission.setState(target);
        mission.setLastReason((reason != null && !reason.isBlank()) ? reason.trim() : eventType);
        mission.setUpdatedAt(System.currentTimeMillis());
        if (target == MissionLifecycleState.RUNNING && mission.getExecutingPlanVersion() == null) {
            mission.setExecutingPlanVersion(mission.getCurrentPlanVersion());
        }
        mission = missionRepo.save(mission);
        appendAudit(mission, userId, eventType, from, target, mission.getLastReason(), correlationId);
        return toResponse(mission);
    }

    @Transactional
    public PlanVersionSnapshot revisePlan(Long userId, String missionId, RevisePlanRequest request) {
        if (request == null || request.newPlan() == null) {
            throw new AgentValidationException("newPlan is required");
        }
        MissionEntity mission = requireMission(userId, missionId);
        if (mission.getState().isTerminal()) {
            throw new IllegalStateException("Cannot revise terminal mission in state " + mission.getState());
        }
        MissionPlanVersionEntity prev = latestVersionEntity(mission);
        MissionOrganizationPlan prevPlan = deserializePlan(prev.getPlanJson());
        int nextVer = prev.getVersionNumber() + 1;

        PlanDiffResult diff = computeDiff(
                prev.getVersionNumber(), nextVer, prevPlan, request.newPlan(),
                request.completedTaskKeys(), request.runningTaskKeys()
        );

        // Revoke any persisted approvals for changed tasks AND MISSION_PLAN when reapproval is required
        Set<String> keysToRevoke = new LinkedHashSet<>(diff.invalidatedApprovalTaskKeys());
        if (diff.requiresReapproval()) {
            keysToRevoke.add("MISSION_PLAN");
        }
        if (!keysToRevoke.isEmpty()) {
            List<MissionApprovalEntity> toRevoke = approvalRepo
                    .findByMissionRefIdAndTaskKeyInAndRevokedFalse(mission.getId(), keysToRevoke);
            for (MissionApprovalEntity a : toRevoke) {
                a.setRevoked(true);
            }
            approvalRepo.saveAll(toRevoke);
        }

        long now = System.currentTimeMillis();
        String hash = computePlanHash(request.newPlan());
        MissionPlanVersionEntity saved = versionRepo.save(MissionPlanVersionEntity.builder()
                .missionRefId(mission.getId())
                .missionId(mission.getMissionId())
                .workflowId(mission.getWorkflowId())
                .versionNumber(nextVer)
                .planJson(serializePlan(request.newPlan()))
                .planHash(hash)
                .reason(request.reason() != null ? request.reason() : "Plan revised")
                .createdByUserId(userId)
                .createdAt(now)
                .approved(false)
                .rolledBack(false)
                .sourceVersion(prev.getVersionNumber())
                .build());

        MissionLifecycleState from = mission.getState();
        mission.setCurrentPlanVersion(nextVer);
        mission.setUpdatedAt(now);
        mission.setLastReason(saved.getReason());
        if (diff.requiresReapproval() && !mission.getState().isTerminal() && mission.getState() != MissionLifecycleState.RUNNING) {
            mission.setState(MissionLifecycleState.AWAITING_APPROVAL);
        }
        mission = missionRepo.save(mission);
        appendAudit(mission, userId, "PLAN_VERSION_CREATED", from, mission.getState(),
                "v" + nextVer + " created (requiresReapproval=" + diff.requiresReapproval() + ")", request.correlationId());
        return toSnapshot(saved);
    }

    @Transactional
    public PlanVersionSnapshot rollbackPlan(Long userId, String missionId, RollbackPlanRequest request) {
        if (request == null || request.targetVersion() <= 0) {
            throw new AgentValidationException("Valid targetVersion is required");
        }
        MissionEntity mission = requireMission(userId, missionId);
        if (mission.getState().isTerminal()) {
            throw new IllegalStateException("Cannot rollback terminal mission in state " + mission.getState());
        }
        MissionPlanVersionEntity source = versionRepo
                .findByMissionRefIdAndVersionNumber(mission.getId(), request.targetVersion())
                .orElseThrow(() -> new AgentValidationException("Plan version not found: v" + request.targetVersion()));

        int nextVer = mission.getCurrentPlanVersion() + 1;
        long now = System.currentTimeMillis();
        MissionPlanVersionEntity rolled = versionRepo.save(MissionPlanVersionEntity.builder()
                .missionRefId(mission.getId())
                .missionId(mission.getMissionId())
                .workflowId(mission.getWorkflowId())
                .versionNumber(nextVer)
                .planJson(source.getPlanJson())
                .planHash(source.getPlanHash())
                .reason(request.reason() != null ? request.reason() : "Rolled back from v" + source.getVersionNumber())
                .createdByUserId(userId)
                .createdAt(now)
                .approved(false)
                .rolledBack(true)
                .sourceVersion(source.getVersionNumber())
                .build());

        mission.setCurrentPlanVersion(nextVer);
        mission.setUpdatedAt(now);
        mission.setLastReason(rolled.getReason());
        mission = missionRepo.save(mission);
        appendAudit(mission, userId, "PLAN_ROLLED_BACK", mission.getState(), mission.getState(),
                "Created v" + nextVer + " from immutable snapshot v" + source.getVersionNumber(), request.correlationId());
        return toSnapshot(rolled);
    }

    @Transactional(readOnly = true)
    public PlanDiffResult compareVersions(Long userId, String missionId, int fromVersion, int toVersion) {
        MissionEntity mission = requireMission(userId, missionId);
        MissionPlanVersionEntity from = versionRepo.findByMissionRefIdAndVersionNumber(mission.getId(), fromVersion)
                .orElseThrow(() -> new AgentValidationException("Plan version not found: v" + fromVersion));
        MissionPlanVersionEntity to = versionRepo.findByMissionRefIdAndVersionNumber(mission.getId(), toVersion)
                .orElseThrow(() -> new AgentValidationException("Plan version not found: v" + toVersion));
        return computeDiff(fromVersion, toVersion, deserializePlan(from.getPlanJson()), deserializePlan(to.getPlanJson()), Set.of(), Set.of());
    }

    @Transactional
    public PlanVersionSnapshot approvePlan(Long userId, String missionId, ApprovePlanRequest request) {
        if (request == null) {
            throw new AgentValidationException("ApprovePlanRequest is required");
        }
        MissionEntity mission = requireMission(userId, missionId);
        MissionPlanVersionEntity current = latestVersionEntity(mission);
        if (request.planVersion() != current.getVersionNumber()) {
            throw new IllegalStateException("Stale approval rejected: expected v" + current.getVersionNumber() + " got v" + request.planVersion());
        }
        if (request.expectedPlanHash() != null && !request.expectedPlanHash().equals(current.getPlanHash())) {
            throw new IllegalStateException("Approval action-hash mismatch for plan v" + current.getVersionNumber());
        }
        // Idempotent retry guard: never create duplicate approval rows for an already-approved version
        if (Boolean.TRUE.equals(current.getApproved())) {
            return toSnapshot(current);
        }
        long now = System.currentTimeMillis();
        long ttlSec = (request.ttlSeconds() != null && request.ttlSeconds() > 0) ? request.ttlSeconds() : DEFAULT_APPROVAL_TTL_SECONDS;
        current.setApproved(true);
        current.setApprovedByUserId(userId);
        current.setApprovedAt(now);
        current = versionRepo.save(current);

        approvalRepo.save(MissionApprovalEntity.builder()
                .approvalId(UUID.randomUUID().toString())
                .missionRefId(mission.getId())
                .tenantId(userId)
                .missionId(missionId)
                .workflowId(mission.getWorkflowId())
                .planVersion(current.getVersionNumber())
                .taskKey("MISSION_PLAN")
                .operation("APPROVE_PLAN")
                .actionHash(current.getPlanHash())
                .approvedByUserId(userId)
                .approvedAt(now)
                .expiresAt(now + (ttlSec * 1000L))
                .revoked(false)
                .build());

        MissionLifecycleState from = mission.getState();
        if (from == MissionLifecycleState.AWAITING_APPROVAL || from == MissionLifecycleState.PLANNED || from == MissionLifecycleState.BLOCKED) {
            mission.setState(MissionLifecycleState.APPROVED);
        }
        mission.setLastReason(request.reason() != null ? request.reason() : "Plan v" + current.getVersionNumber() + " approved");
        mission.setUpdatedAt(now);
        mission = missionRepo.save(mission);
        appendAudit(mission, userId, "PLAN_APPROVED", from, mission.getState(), mission.getLastReason(), request.correlationId());
        return toSnapshot(current);
    }

    public boolean isApprovalValid(
            MissionApprovalRecord approval,
            Long tenantId,
            String missionId,
            Long workflowId,
            int planVersion,
            String taskKey,
            String operation,
            String actionHash,
            long nowEpochMs
    ) {
        if (approval == null || approval.revoked()) return false;
        if (!Objects.equals(approval.tenantId(), tenantId)) return false;
        if (!Objects.equals(approval.missionId(), missionId)) return false;
        if (approval.workflowId() != null && !Objects.equals(approval.workflowId(), workflowId)) return false;
        if (approval.planVersion() != planVersion) return false;
        if (!Objects.equals(approval.taskKey(), taskKey)) return false;
        if (!Objects.equals(approval.operation(), operation)) return false;
        if (!Objects.equals(approval.actionHash(), actionHash)) return false;
        return approval.expiresAt() > nowEpochMs;
    }

    public boolean isApprovalValid(
            MissionApprovalRecord approval,
            Long tenantId,
            String missionId,
            int planVersion,
            String taskKey,
            String operation,
            String actionHash,
            long nowEpochMs
    ) {
        return isApprovalValid(approval, tenantId, missionId, approval != null ? approval.workflowId() : null,
                planVersion, taskKey, operation, actionHash, nowEpochMs);
    }

    @Transactional
    public void recordExternalAuditIfPresent(
            Long userId,
            String missionId,
            String eventType,
            String reason,
            String correlationId
    ) {
        if (userId == null || userId <= 0 || missionId == null || missionId.isBlank()) {
            return;
        }
        Optional<MissionEntity> missionOpt = missionRepo.findByMissionId(missionId);
        if (missionOpt.isEmpty()) {
            return;
        }
        MissionEntity mission = missionOpt.get();
        if (!Objects.equals(mission.getUserId(), userId)) {
            return;
        }
        appendAudit(mission, userId, eventType, mission.getState(), mission.getState(), reason, correlationId);
    }

    @Transactional
    public WorkflowSyncOutcome syncFromWorkflowOutcome(Long workflowId, boolean completed, String reason, String correlationId) {
        return syncFromWorkflowStatus(
                workflowId,
                completed ? WorkflowStatus.COMPLETED : WorkflowStatus.FAILED,
                null,
                reason,
                correlationId
        );
    }

    @Transactional
    public WorkflowSyncOutcome syncFromWorkflowStatus(
            Long workflowId,
            WorkflowStatus targetWorkflowStatus,
            Long eventGeneration,
            String reason,
            String correlationId
    ) {
        if (workflowId == null || targetWorkflowStatus == null) {
            return WorkflowSyncOutcome.IGNORED_TRANSITION_NOT_ALLOWED;
        }
        MissionLifecycleState target = mapWorkflowStatus(targetWorkflowStatus);
        if (target == null) {
            return WorkflowSyncOutcome.IGNORED_TRANSITION_NOT_ALLOWED;
        }
        String safeReason = (reason != null && !reason.isBlank())
                ? reason.trim()
                : "Workflow status " + targetWorkflowStatus.name().toLowerCase(Locale.ROOT);
        if (safeReason.length() > 512) {
            safeReason = safeReason.substring(0, 512);
        }

        for (int attempt = 1; attempt <= MAX_SYNC_OPTIMISTIC_RETRIES; attempt++) {
            try {
                Optional<MissionEntity> missionOpt = missionRepo.findFirstByWorkflowIdOrderByIdDesc(workflowId);
                if (missionOpt.isEmpty()) {
                    return WorkflowSyncOutcome.MISSION_NOT_FOUND;
                }
                MissionEntity mission = missionOpt.get();
                long currentGen = mission.getGeneration() != null ? mission.getGeneration() : 1L;
                if (eventGeneration != null && eventGeneration > 0L && eventGeneration < currentGen) {
                    log.warn("Ignoring stale workflow sync event: missionId={} workflowId={} eventGen={} currentGen={} target={} corrId={}",
                            mission.getMissionId(), workflowId, eventGeneration, currentGen, target, correlationId);
                    return WorkflowSyncOutcome.IGNORED_STALE_GENERATION;
                }
                MissionLifecycleState from = mission.getState();
                if (from == target) {
                    return WorkflowSyncOutcome.IDEMPOTENT_NOOP;
                }
                if (from.isTerminal()) {
                    log.warn("Ignoring workflow sync for terminal mission: missionId={} workflowId={} from={} target={} eventGen={} corrId={}",
                            mission.getMissionId(), workflowId, from, target, eventGeneration, correlationId);
                    return WorkflowSyncOutcome.IGNORED_TERMINAL_STATE;
                }
                if (!isSyncTransitionAllowed(from, target)) {
                    log.warn("Ignoring disallowed workflow sync transition: missionId={} workflowId={} from={} target={} eventGen={} corrId={}",
                            mission.getMissionId(), workflowId, from, target, eventGeneration, correlationId);
                    return WorkflowSyncOutcome.IGNORED_TRANSITION_NOT_ALLOWED;
                }

                mission.setState(target);
                if (eventGeneration != null && eventGeneration > currentGen) {
                    mission.setGeneration(eventGeneration);
                }
                mission.setLastReason(safeReason);
                mission.setUpdatedAt(System.currentTimeMillis());
                mission = missionRepo.save(mission);
                appendAudit(
                        mission,
                        mission.getUserId(),
                        "MISSION_" + target.name(),
                        from,
                        target,
                        safeReason,
                        correlationId
                );
                return WorkflowSyncOutcome.UPDATED;
            } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
                if (attempt >= MAX_SYNC_OPTIMISTIC_RETRIES) {
                    log.error("Mission lifecycle sync exhausted optimistic-lock retries: workflowId={} target={} attempts={} eventGen={} corrId={}",
                            workflowId, target, attempt, eventGeneration, correlationId, ex);
                    throw ex;
                }
                log.warn("Retrying mission lifecycle sync after optimistic-lock conflict: workflowId={} target={} attempt={}/{} corrId={}",
                        workflowId, target, attempt, MAX_SYNC_OPTIMISTIC_RETRIES, correlationId);
            }
        }
        return WorkflowSyncOutcome.IDEMPOTENT_NOOP;
    }

    private static MissionLifecycleState mapWorkflowStatus(WorkflowStatus status) {
        return switch (status) {
            case RUNNING -> MissionLifecycleState.RUNNING;
            case PAUSED -> MissionLifecycleState.PAUSED;
            case COMPLETED -> MissionLifecycleState.COMPLETED;
            case FAILED -> MissionLifecycleState.FAILED;
            case CANCELLED -> MissionLifecycleState.CANCELLED;
            default -> null;
        };
    }

    private static boolean isSyncTransitionAllowed(MissionLifecycleState from, MissionLifecycleState target) {
        if (target == MissionLifecycleState.COMPLETED
                || target == MissionLifecycleState.FAILED
                || target == MissionLifecycleState.CANCELLED) {
            return !from.isTerminal();
        }
        if (target == MissionLifecycleState.RUNNING) {
            return SYNC_RUNNING_ALLOWED_FROM.contains(from);
        }
        if (target == MissionLifecycleState.PAUSED) {
            return SYNC_PAUSED_ALLOWED_FROM.contains(from);
        }
        return false;
    }

    @Transactional
    public RecoveryResult reconcileRecovery(
            Long userId,
            String missionId,
            long incomingGeneration,
            Map<String, String> taskStatuses,
            String correlationId
    ) {
        MissionEntity mission = requireMission(userId, missionId);
        if (incomingGeneration < mission.getGeneration()) {
            appendAudit(mission, userId, "RECOVERY_REJECTED_STALE_GEN", mission.getState(), mission.getState(),
                    "Rejected stale worker generation " + incomingGeneration + " < " + mission.getGeneration(), correlationId);
            return new RecoveryResult(false, missionId, mission.getGeneration(), mission.getState(),
                    List.of(), List.of(), "Stale worker generation rejected");
        }
        mission.setGeneration(incomingGeneration + 1);
        mission.setUpdatedAt(System.currentTimeMillis());
        mission = missionRepo.save(mission);

        MissionOrganizationPlan plan = deserializePlan(latestVersionEntity(mission).getPlanJson());
        List<String> preserved = new ArrayList<>();
        List<String> eligible = new ArrayList<>();
        Map<String, String> statuses = taskStatuses != null ? taskStatuses : Map.of();
        for (MissionTaskNode t : plan.tasks()) {
            String st = statuses.getOrDefault(t.taskKey(), "PENDING").toUpperCase(Locale.ROOT);
            if ("COMPLETED".equals(st)) {
                preserved.add(t.taskKey());
            } else {
                eligible.add(t.taskKey());
            }
        }
        appendAudit(mission, userId, "MISSION_RECOVERY_RECONCILED", mission.getState(), mission.getState(),
                "Preserved " + preserved.size() + " completed task(s); " + eligible.size() + " eligible for recovery", correlationId);
        return new RecoveryResult(true, missionId, mission.getGeneration(), mission.getState(),
                preserved, eligible, "Recovery reconciled cleanly");
    }

    public PlanDiffResult computeDiff(
            int fromVersion,
            int toVersion,
            MissionOrganizationPlan fromPlan,
            MissionOrganizationPlan toPlan,
            Set<String> completedTaskKeys,
            Set<String> runningTaskKeys
    ) {
        Map<String, MissionTaskNode> before = indexTasks(fromPlan);
        Map<String, MissionTaskNode> after = indexTasks(toPlan);
        Set<String> completed = completedTaskKeys != null ? completedTaskKeys : Set.of();
        Set<String> running = runningTaskKeys != null ? runningTaskKeys : Set.of();

        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> modified = new ArrayList<>();
        List<String> changedDeps = new ArrayList<>();
        List<String> changedAgents = new ArrayList<>();
        List<String> changedCaps = new ArrayList<>();
        List<String> changedApprovals = new ArrayList<>();
        List<String> changedCriteria = new ArrayList<>();
        List<String> invalidatedApprovals = new ArrayList<>();
        boolean affectsActive = false;

        for (String key : after.keySet()) {
            if (!before.containsKey(key)) added.add(key);
        }
        for (String key : before.keySet()) {
            if (!after.containsKey(key)) {
                removed.add(key);
                if (completed.contains(key) || running.contains(key)) affectsActive = true;
                if (before.get(key).requiresApproval()) invalidatedApprovals.add(key);
            }
        }
        for (Map.Entry<String, MissionTaskNode> e : after.entrySet()) {
            String key = e.getKey();
            MissionTaskNode prev = before.get(key);
            if (prev == null) continue;
            MissionTaskNode next = e.getValue();
            boolean changed = false;
            if (!Objects.equals(prev.dependsOn(), next.dependsOn())) {
                changedDeps.add(key);
                changed = true;
            }
            if (!Objects.equals(prev.assignedAgentKey(), next.assignedAgentKey())) {
                changedAgents.add(key);
                changed = true;
            }
            if (prev.requiresApproval() != next.requiresApproval()
                    || !Objects.equals(prev.approvalCategory(), next.approvalCategory())) {
                changedApprovals.add(key);
                changed = true;
            }
            if (!Objects.equals(prev.acceptanceCriteria(), next.acceptanceCriteria())) {
                changedCriteria.add(key);
                changed = true;
            }
            if (!Objects.equals(prev.name(), next.name()) || prev.maxRetries() != next.maxRetries()) {
                changed = true;
            }
            if (changed) {
                modified.add(key);
                if (completed.contains(key) || running.contains(key)) affectsActive = true;
                if (prev.requiresApproval() || next.requiresApproval()) invalidatedApprovals.add(key);
            }
        }

        boolean requiresReapproval = !changedApprovals.isEmpty() || !added.isEmpty() || !removed.isEmpty() || !changedAgents.isEmpty() || !changedDeps.isEmpty();
        return new PlanDiffResult(
                fromVersion, toVersion, added, removed, modified,
                changedDeps, changedAgents, changedCaps, changedApprovals, changedCriteria,
                requiresReapproval, affectsActive, invalidatedApprovals
        );
    }

    public String computePlanHash(MissionOrganizationPlan plan) {
        try {
            String json = MAPPER.writeValueAsString(plan);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return Integer.toHexString(Objects.hashCode(plan));
        }
    }

    private void appendAudit(
            MissionEntity mission,
            Long actorUserId,
            String eventType,
            MissionLifecycleState from,
            MissionLifecycleState to,
            String reason,
            String correlationId
    ) {
        String eventId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        auditRepo.save(MissionAuditEventEntity.builder()
                .eventId(eventId)
                .missionRefId(mission.getId())
                .tenantId(mission.getUserId())
                .missionId(mission.getMissionId())
                .workflowId(mission.getWorkflowId())
                .planVersion(mission.getCurrentPlanVersion())
                .actor("user:" + actorUserId)
                .eventType(eventType)
                .fromState(from != null ? from.name() : null)
                .toState(to != null ? to.name() : null)
                .reason(reason)
                .correlationId(correlationId)
                .createdAt(now)
                .build());
        if (workflowEventRecorder != null && mission.getWorkflowId() != null) {
            try {
                workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                        .workflowId(mission.getWorkflowId())
                        .eventId("mission-" + eventId)
                        .eventType(eventType)
                        .eventCategory("GOVERNANCE")
                        .sourceService("orchestrator-service")
                        .previousState(from != null ? from.name() : null)
                        .newState(to != null ? to.name() : null)
                        .status("SUCCESS")
                        .message(reason)
                        .correlationId(correlationId)
                        .timestamp(now)
                        .metadata(Map.of("missionId", mission.getMissionId(), "planVersion", mission.getCurrentPlanVersion()))
                        .build());
            } catch (Exception ex) {
                log.warn("Failed to mirror mission audit event to WorkflowEventRecorder: {}", ex.getMessage());
            }
        }
    }

    private MissionEntity requireMission(Long userId, String missionId) {
        requireUserId(userId);
        MissionEntity mission = missionRepo.findByMissionId(missionId)
                .orElseThrow(() -> new AgentValidationException("Mission not found: " + missionId));
        requireOwner(mission, userId);
        if (enterpriseService != null && mission.getOrgRefId() != null) {
            enterpriseService.verifyOrgAccess(userId, mission.getOrgRefId(), false);
        }
        return mission;
    }

    private MissionPlanVersionEntity latestVersionEntity(MissionEntity mission) {
        List<MissionPlanVersionEntity> all = versionRepo.findByMissionRefIdOrderByVersionNumberAsc(mission.getId());
        if (all.isEmpty()) {
            throw new AgentValidationException("No plan versions exist for mission: " + mission.getMissionId());
        }
        return all.get(all.size() - 1);
    }

    private static void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
    }

    private static void requireOwner(MissionEntity mission, Long userId) {
        if (!Objects.equals(mission.getUserId(), userId)) {
            throw new UnauthorizedException("Cross-tenant mission access denied for missionId=" + mission.getMissionId());
        }
    }

    private static String serializePlan(MissionOrganizationPlan plan) {
        try {
            return MAPPER.writeValueAsString(plan);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize mission plan snapshot", ex);
        }
    }

    private static MissionOrganizationPlan deserializePlan(String json) {
        try {
            return MAPPER.readValue(json, MissionOrganizationPlan.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize mission plan snapshot", ex);
        }
    }

    private PlanVersionSnapshot toSnapshot(MissionPlanVersionEntity e) {
        return new PlanVersionSnapshot(
                e.getVersionNumber(), e.getMissionId(), e.getWorkflowId(),
                deserializePlan(e.getPlanJson()), e.getPlanHash(), e.getReason(),
                e.getCreatedByUserId(), e.getCreatedAt(), Boolean.TRUE.equals(e.getApproved()),
                e.getApprovedByUserId(), e.getApprovedAt(), Boolean.TRUE.equals(e.getRolledBack()),
                e.getSourceVersion()
        );
    }

    private MissionAuditEntry toAuditEntry(MissionAuditEventEntity e) {
        return new MissionAuditEntry(
                e.getEventId(), e.getTenantId(), e.getMissionId(), e.getWorkflowId(),
                e.getPlanVersion(), e.getActor(), e.getEventType(),
                e.getFromState(), e.getToState(), e.getReason(),
                e.getCreatedAt(), e.getCorrelationId()
        );
    }

    private static Map<String, MissionTaskNode> indexTasks(MissionOrganizationPlan plan) {
        Map<String, MissionTaskNode> map = new LinkedHashMap<>();
        if (plan != null && plan.tasks() != null) {
            for (MissionTaskNode t : plan.tasks()) {
                map.put(t.taskKey(), t);
            }
        }
        return map;
    }

    private static MissionStateResponse toResponse(MissionEntity mission) {
        Set<MissionLifecycleState> allowed = ALLOWED_TRANSITIONS.getOrDefault(mission.getState(), Set.of());
        return new MissionStateResponse(
                mission.getMissionId(), mission.getWorkflowId(), mission.getUserId(), mission.getState(),
                mission.getCurrentPlanVersion(), mission.getExecutingPlanVersion(), mission.getGeneration(),
                allowed, mission.getLastReason(), mission.getUpdatedAt()
        );
    }
}
