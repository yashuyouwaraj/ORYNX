package com.orynx.orchestrator.agent.org;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionOrganizationPlan;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.MissionTaskNode;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 4: Mission Governance, Versioning & Lifecycle Control.
 * Manages strict state transitions, immutable plan versions, change impact analysis,
 * action-hash-bound approval validation/invalidation, generation-fenced recovery,
 * and traceable audit history (forwarding to WorkflowEventRecorder when linked to a workflow).
 */
@Service
@Slf4j
public class MissionLifecycleService {

    private static final long DEFAULT_APPROVAL_TTL_SECONDS = 3_600L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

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

    private static final class MissionRecord {
        final String missionId;
        final Long ownerUserId;
        Long workflowId;
        MissionLifecycleState state = MissionLifecycleState.DRAFT;
        int currentVersion = 0;
        Integer executingVersion;
        long generation = 1L;
        String lastReason = "Mission initialized";
        long updatedAt = System.currentTimeMillis();
        final List<PlanVersionSnapshot> versions = new ArrayList<>();
        final List<MissionApprovalRecord> approvals = new ArrayList<>();
        final List<MissionAuditEntry> audit = new ArrayList<>();

        MissionRecord(String missionId, Long ownerUserId) {
            this.missionId = missionId;
            this.ownerUserId = ownerUserId;
        }
    }

    private final Map<String, MissionRecord> missions = new ConcurrentHashMap<>();
    private final WorkflowEventRecorder workflowEventRecorder;

    public MissionLifecycleService() {
        this(null);
    }

    @Autowired
    public MissionLifecycleService(@Autowired(required = false) WorkflowEventRecorder workflowEventRecorder) {
        this.workflowEventRecorder = workflowEventRecorder;
    }

    public MissionStateResponse registerPlannedMission(Long userId, MissionOrganizationPlan plan, Long workflowId, String correlationId) {
        requireUserId(userId);
        if (plan == null || plan.missionId() == null || plan.missionId().isBlank()) {
            throw new AgentValidationException("Mission plan with missionId is required");
        }
        MissionRecord record = missions.computeIfAbsent(plan.missionId(), id -> new MissionRecord(id, userId));
        synchronized (record) {
            requireOwner(record, userId);
            if (workflowId != null) {
                record.workflowId = workflowId;
            }
            if (record.versions.isEmpty()) {
                int v = 1;
                long now = System.currentTimeMillis();
                String hash = computePlanHash(plan);
                record.versions.add(new PlanVersionSnapshot(
                        v, record.missionId, record.workflowId, plan, hash,
                        "Initial mission plan", userId, now, false, null, null, false, null
                ));
                record.currentVersion = v;
                MissionLifecycleState from = record.state;
                MissionLifecycleState target = (plan.approvalCheckpoints() != null && !plan.approvalCheckpoints().isEmpty())
                        ? MissionLifecycleState.AWAITING_APPROVAL
                        : MissionLifecycleState.PLANNED;
                if (from == MissionLifecycleState.DRAFT) {
                    record.state = MissionLifecycleState.PLANNED;
                    appendAudit(record, userId, "MISSION_PLANNED", from, MissionLifecycleState.PLANNED, "Initial plan v1 created", correlationId);
                    if (target == MissionLifecycleState.AWAITING_APPROVAL) {
                        record.state = MissionLifecycleState.AWAITING_APPROVAL;
                        appendAudit(record, userId, "APPROVAL_REQUESTED", MissionLifecycleState.PLANNED, target,
                                "Plan requires human approval checkpoints", correlationId);
                    }
                }
                record.lastReason = "Initial plan v1 created";
                record.updatedAt = now;
            }
            return toResponse(record);
        }
    }

    public MissionStateResponse getState(Long userId, String missionId) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            return toResponse(record);
        }
    }

    public List<PlanVersionSnapshot> listVersions(Long userId, String missionId) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            return List.copyOf(record.versions);
        }
    }

    public List<MissionAuditEntry> listAudit(Long userId, String missionId) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            return List.copyOf(record.audit);
        }
    }

    public MissionStateResponse transition(Long userId, String missionId, MissionLifecycleState target, String eventType, String reason, String correlationId) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            MissionLifecycleState from = record.state;
            if (from == target && (target == MissionLifecycleState.PAUSED || target == MissionLifecycleState.CANCELLED)) {
                return toResponse(record);
            }
            if (from.isTerminal()) {
                throw new IllegalStateException("Cannot transition terminal mission from " + from + " to " + target);
            }
            Set<MissionLifecycleState> allowed = ALLOWED_TRANSITIONS.getOrDefault(from, Set.of());
            if (!allowed.contains(target)) {
                throw new IllegalStateException("Invalid mission transition: " + from + " -> " + target);
            }
            record.state = target;
            record.lastReason = (reason != null && !reason.isBlank()) ? reason.trim() : eventType;
            record.updatedAt = System.currentTimeMillis();
            if (target == MissionLifecycleState.RUNNING && record.executingVersion == null) {
                record.executingVersion = record.currentVersion;
            }
            appendAudit(record, userId, eventType, from, target, record.lastReason, correlationId);
            return toResponse(record);
        }
    }

    public PlanVersionSnapshot revisePlan(Long userId, String missionId, RevisePlanRequest request) {
        if (request == null || request.newPlan() == null) {
            throw new AgentValidationException("newPlan is required");
        }
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            if (record.state.isTerminal()) {
                throw new IllegalStateException("Cannot revise terminal mission in state " + record.state);
            }
            PlanVersionSnapshot prev = latestVersion(record);
            PlanDiffResult diff = computeDiff(
                    prev.version(), prev.version() + 1,
                    prev.plan(), request.newPlan(),
                    request.completedTaskKeys(), request.runningTaskKeys()
            );

            // Invalidate approvals for any task whose operation/parameters changed
            if (!diff.invalidatedApprovalTaskKeys().isEmpty()) {
                Set<String> invalidated = new HashSet<>(diff.invalidatedApprovalTaskKeys());
                for (int i = 0; i < record.approvals.size(); i++) {
                    MissionApprovalRecord a = record.approvals.get(i);
                    if (!a.revoked() && invalidated.contains(a.taskKey())) {
                        record.approvals.set(i, new MissionApprovalRecord(
                                a.approvalId(), a.tenantId(), a.missionId(), a.workflowId(),
                                a.planVersion(), a.taskKey(), a.operation(), a.actionHash(),
                                a.approvedByUserId(), a.approvedAt(), a.expiresAt(), true
                        ));
                    }
                }
            }

            int nextVer = prev.version() + 1;
            long now = System.currentTimeMillis();
            String hash = computePlanHash(request.newPlan());
            PlanVersionSnapshot snap = new PlanVersionSnapshot(
                    nextVer, record.missionId, record.workflowId, request.newPlan(), hash,
                    request.reason() != null ? request.reason() : "Plan revised",
                    userId, now, false, null, null, false, prev.version()
            );
            record.versions.add(snap);
            record.currentVersion = nextVer;
            record.updatedAt = now;
            record.lastReason = snap.reason();

            MissionLifecycleState from = record.state;
            if (diff.requiresReapproval() && !record.state.isTerminal() && record.state != MissionLifecycleState.RUNNING) {
                record.state = MissionLifecycleState.AWAITING_APPROVAL;
            }
            appendAudit(record, userId, "PLAN_VERSION_CREATED", from, record.state,
                    "v" + nextVer + " created (requiresReapproval=" + diff.requiresReapproval() + ")", request.correlationId());
            return snap;
        }
    }

    public PlanVersionSnapshot rollbackPlan(Long userId, String missionId, RollbackPlanRequest request) {
        if (request == null || request.targetVersion() <= 0) {
            throw new AgentValidationException("Valid targetVersion is required");
        }
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            if (record.state.isTerminal()) {
                throw new IllegalStateException("Cannot rollback terminal mission in state " + record.state);
            }
            PlanVersionSnapshot source = record.versions.stream()
                    .filter(v -> v.version() == request.targetVersion())
                    .findFirst()
                    .orElseThrow(() -> new AgentValidationException("Plan version not found: v" + request.targetVersion()));

            int nextVer = record.currentVersion + 1;
            long now = System.currentTimeMillis();
            PlanVersionSnapshot rolled = new PlanVersionSnapshot(
                    nextVer, record.missionId, record.workflowId, source.plan(), computePlanHash(source.plan()),
                    request.reason() != null ? request.reason() : "Rolled back from v" + source.version(),
                    userId, now, false, null, null, true, source.version()
            );
            record.versions.add(rolled);
            record.currentVersion = nextVer;
            record.updatedAt = now;
            record.lastReason = rolled.reason();
            appendAudit(record, userId, "PLAN_ROLLED_BACK", record.state, record.state,
                    "Created v" + nextVer + " from immutable snapshot v" + source.version(), request.correlationId());
            return rolled;
        }
    }

    public PlanDiffResult compareVersions(Long userId, String missionId, int fromVersion, int toVersion) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            PlanVersionSnapshot from = findVersion(record, fromVersion);
            PlanVersionSnapshot to = findVersion(record, toVersion);
            return computeDiff(fromVersion, toVersion, from.plan(), to.plan(), Set.of(), Set.of());
        }
    }

    public PlanVersionSnapshot approvePlan(Long userId, String missionId, ApprovePlanRequest request) {
        if (request == null) {
            throw new AgentValidationException("ApprovePlanRequest is required");
        }
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            PlanVersionSnapshot current = latestVersion(record);
            if (request.planVersion() != current.version()) {
                throw new IllegalStateException("Stale approval rejected: expected v" + current.version() + " got v" + request.planVersion());
            }
            if (request.expectedPlanHash() != null && !request.expectedPlanHash().equals(current.planHash())) {
                throw new IllegalStateException("Approval action-hash mismatch for plan v" + current.version());
            }
            long now = System.currentTimeMillis();
            long ttlSec = (request.ttlSeconds() != null && request.ttlSeconds() > 0) ? request.ttlSeconds() : DEFAULT_APPROVAL_TTL_SECONDS;
            PlanVersionSnapshot approvedSnap = new PlanVersionSnapshot(
                    current.version(), current.missionId(), current.workflowId(), current.plan(),
                    current.planHash(), current.reason(), current.createdByUserId(), current.createdAt(),
                    true, userId, now, current.rolledBack(), current.sourceVersion()
            );
            record.versions.set(record.versions.size() - 1, approvedSnap);
            record.approvals.add(new MissionApprovalRecord(
                    UUID.randomUUID().toString(), userId, missionId, record.workflowId,
                    current.version(), "MISSION_PLAN", "APPROVE_PLAN", current.planHash(),
                    userId, now, now + (ttlSec * 1000L), false
            ));
            MissionLifecycleState from = record.state;
            if (from == MissionLifecycleState.AWAITING_APPROVAL || from == MissionLifecycleState.PLANNED || from == MissionLifecycleState.BLOCKED) {
                record.state = MissionLifecycleState.APPROVED;
            }
            record.lastReason = request.reason() != null ? request.reason() : "Plan v" + current.version() + " approved";
            record.updatedAt = now;
            appendAudit(record, userId, "PLAN_APPROVED", from, record.state, record.lastReason, request.correlationId());
            return approvedSnap;
        }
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
        if (approval == null || approval.revoked()) return false;
        if (!Objects.equals(approval.tenantId(), tenantId)) return false;
        if (!Objects.equals(approval.missionId(), missionId)) return false;
        if (approval.planVersion() != planVersion) return false;
        if (!Objects.equals(approval.taskKey(), taskKey)) return false;
        if (!Objects.equals(approval.operation(), operation)) return false;
        if (!Objects.equals(approval.actionHash(), actionHash)) return false;
        return approval.expiresAt() > nowEpochMs;
    }

    public RecoveryResult reconcileRecovery(
            Long userId,
            String missionId,
            long incomingGeneration,
            Map<String, String> taskStatuses,
            String correlationId
    ) {
        MissionRecord record = requireMission(userId, missionId);
        synchronized (record) {
            if (incomingGeneration < record.generation) {
                appendAudit(record, userId, "RECOVERY_REJECTED_STALE_GEN", record.state, record.state,
                        "Rejected stale worker generation " + incomingGeneration + " < " + record.generation, correlationId);
                return new RecoveryResult(false, missionId, record.generation, record.state,
                        List.of(), List.of(), "Stale worker generation rejected");
            }
            record.generation = incomingGeneration + 1;
            List<String> preserved = new ArrayList<>();
            List<String> eligible = new ArrayList<>();
            Map<String, String> statuses = taskStatuses != null ? taskStatuses : Map.of();
            for (MissionTaskNode t : latestVersion(record).plan().tasks()) {
                String st = statuses.getOrDefault(t.taskKey(), "PENDING").toUpperCase(Locale.ROOT);
                if ("COMPLETED".equals(st)) {
                    preserved.add(t.taskKey());
                } else {
                    eligible.add(t.taskKey());
                }
            }
            appendAudit(record, userId, "MISSION_RECOVERY_RECONCILED", record.state, record.state,
                    "Preserved " + preserved.size() + " completed task(s); " + eligible.size() + " eligible for recovery", correlationId);
            return new RecoveryResult(true, missionId, record.generation, record.state,
                    preserved, eligible, "Recovery reconciled cleanly");
        }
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
            MissionRecord record,
            Long actorUserId,
            String eventType,
            MissionLifecycleState from,
            MissionLifecycleState to,
            String reason,
            String correlationId
    ) {
        String eventId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        record.audit.add(new MissionAuditEntry(
                eventId, record.ownerUserId, record.missionId, record.workflowId,
                record.currentVersion, "user:" + actorUserId, eventType,
                from != null ? from.name() : null,
                to != null ? to.name() : null,
                reason, now, correlationId
        ));
        if (workflowEventRecorder != null && record.workflowId != null) {
            try {
                workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                        .workflowId(record.workflowId)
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
                        .metadata(Map.of("missionId", record.missionId, "planVersion", record.currentVersion))
                        .build());
            } catch (Exception ex) {
                log.warn("Failed to mirror mission audit event to WorkflowEventRecorder: {}", ex.getMessage());
            }
        }
    }

    private MissionRecord requireMission(Long userId, String missionId) {
        requireUserId(userId);
        MissionRecord record = missions.get(missionId);
        if (record == null) {
            throw new AgentValidationException("Mission not found: " + missionId);
        }
        requireOwner(record, userId);
        return record;
    }

    private static void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
    }

    private static void requireOwner(MissionRecord record, Long userId) {
        if (!Objects.equals(record.ownerUserId, userId)) {
            throw new UnauthorizedException("Cross-tenant mission access denied for missionId=" + record.missionId);
        }
    }

    private static PlanVersionSnapshot latestVersion(MissionRecord record) {
        return record.versions.get(record.versions.size() - 1);
    }

    private static PlanVersionSnapshot findVersion(MissionRecord record, int version) {
        return record.versions.stream()
                .filter(v -> v.version() == version)
                .findFirst()
                .orElseThrow(() -> new AgentValidationException("Plan version not found: v" + version));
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

    private static MissionStateResponse toResponse(MissionRecord record) {
        Set<MissionLifecycleState> allowed = ALLOWED_TRANSITIONS.getOrDefault(record.state, Set.of());
        return new MissionStateResponse(
                record.missionId, record.workflowId, record.ownerUserId, record.state,
                record.currentVersion, record.executingVersion, record.generation,
                allowed, record.lastReason, record.updatedAt
        );
    }
}
