package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MissionLifecycleServiceTest {

    private Map<Long, MissionEntity> missionStore;
    private Map<Long, MissionPlanVersionEntity> versionStore;
    private Map<Long, MissionApprovalEntity> approvalStore;
    private Map<Long, MissionAuditEventEntity> auditStore;
    private AtomicLong idSeq;

    private MissionEntityRepository missionRepo;
    private MissionPlanVersionRepository versionRepo;
    private MissionApprovalRepository approvalRepo;
    private MissionAuditEventRepository auditRepo;

    @BeforeEach
    void setUp() {
        missionStore = new LinkedHashMap<>();
        versionStore = new LinkedHashMap<>();
        approvalStore = new LinkedHashMap<>();
        auditStore = new LinkedHashMap<>();
        idSeq = new AtomicLong(1);

        missionRepo = mock(MissionEntityRepository.class);
        versionRepo = mock(MissionPlanVersionRepository.class);
        approvalRepo = mock(MissionApprovalRepository.class);
        auditRepo = mock(MissionAuditEventRepository.class);

        when(missionRepo.save(any(MissionEntity.class))).thenAnswer(inv -> {
            MissionEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idSeq.getAndIncrement());
            missionStore.put(e.getId(), e);
            return e;
        });
        when(missionRepo.findByMissionId(anyString())).thenAnswer(inv -> {
            String mid = inv.getArgument(0);
            return missionStore.values().stream().filter(m -> mid.equals(m.getMissionId())).findFirst();
        });
        when(missionRepo.findFirstByWorkflowIdOrderByIdDesc(anyLong())).thenAnswer(inv -> {
            Long wid = inv.getArgument(0);
            return missionStore.values().stream()
                    .filter(m -> wid.equals(m.getWorkflowId()))
                    .max(Comparator.comparingLong(MissionEntity::getId));
        });

        when(versionRepo.save(any(MissionPlanVersionEntity.class))).thenAnswer(inv -> {
            MissionPlanVersionEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idSeq.getAndIncrement());
            versionStore.put(e.getId(), e);
            return e;
        });
        when(versionRepo.findByMissionRefIdOrderByVersionNumberAsc(anyLong())).thenAnswer(inv -> {
            Long refId = inv.getArgument(0);
            return versionStore.values().stream()
                    .filter(v -> refId.equals(v.getMissionRefId()))
                    .sorted(Comparator.comparingInt(MissionPlanVersionEntity::getVersionNumber))
                    .toList();
        });
        when(versionRepo.findByMissionRefIdAndVersionNumber(anyLong(), anyInt())).thenAnswer(inv -> {
            Long refId = inv.getArgument(0);
            Integer ver = inv.getArgument(1);
            return versionStore.values().stream()
                    .filter(v -> refId.equals(v.getMissionRefId()) && ver.equals(v.getVersionNumber()))
                    .findFirst();
        });

        when(approvalRepo.save(any(MissionApprovalEntity.class))).thenAnswer(inv -> {
            MissionApprovalEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idSeq.getAndIncrement());
            approvalStore.put(e.getId(), e);
            return e;
        });
        when(approvalRepo.saveAll(anyList())).thenAnswer(inv -> {
            List<MissionApprovalEntity> list = inv.getArgument(0);
            for (MissionApprovalEntity e : list) {
                if (e.getId() == null) e.setId(idSeq.getAndIncrement());
                approvalStore.put(e.getId(), e);
            }
            return list;
        });
        when(approvalRepo.findByMissionRefIdAndTaskKeyInAndRevokedFalse(anyLong(), anyCollection())).thenAnswer(inv -> {
            Long refId = inv.getArgument(0);
            Collection<String> keys = inv.getArgument(1);
            return approvalStore.values().stream()
                    .filter(a -> refId.equals(a.getMissionRefId()) && keys.contains(a.getTaskKey()) && !Boolean.TRUE.equals(a.getRevoked()))
                    .toList();
        });

        when(auditRepo.save(any(MissionAuditEventEntity.class))).thenAnswer(inv -> {
            MissionAuditEventEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idSeq.getAndIncrement());
            auditStore.put(e.getId(), e);
            return e;
        });
        when(auditRepo.findByMissionRefIdOrderByCreatedAtAscIdAsc(anyLong())).thenAnswer(inv -> {
            Long refId = inv.getArgument(0);
            return auditStore.values().stream()
                    .filter(a -> refId.equals(a.getMissionRefId()))
                    .sorted(Comparator.comparingLong(MissionAuditEventEntity::getCreatedAt).thenComparingLong(MissionAuditEventEntity::getId))
                    .toList();
        });
    }

    private MissionLifecycleService newService(WorkflowEventRecorder recorder) {
        return new MissionLifecycleService(missionRepo, versionRepo, approvalRepo, auditRepo, recorder);
    }

    private MissionOrganizationPlan samplePlan(String missionId, boolean approvalRequired, String agentKey, List<String> deps) {
        return new MissionOrganizationPlan(
                missionId, "Deploy service", "STANDARD",
                List.of(DepartmentType.OPERATIONS, DepartmentType.ENGINEERING),
                List.of(),
                List.of(
                        new MissionTaskNode("t1", "Build", DepartmentType.ENGINEERING, agentKey, deps, 0,
                                approvalRequired, approvalRequired ? ApprovalCategory.PRODUCTION_DEPLOYMENT : null,
                                List.of("checks_passed"), 2, true, null)
                ),
                List.of(),
                approvalRequired ? List.of("t1:PRODUCTION_DEPLOYMENT") : List.of(),
                List.of("All checks passed"), 1, 6, Map.of()
        );
    }

    @Test
    void enforcesValidAndInvalidTransitionsAndSurvivesSimulatedServiceRestart() {
        WorkflowEventRecorder recorder = mock(WorkflowEventRecorder.class);
        MissionLifecycleService svc = newService(recorder);

        MissionStateResponse planned = svc.registerPlannedMission(10L, samplePlan("m-1", true, "eng-1", List.of()), 100L, "corr-1");
        assertEquals(MissionLifecycleState.AWAITING_APPROVAL, planned.state());
        assertEquals(1, planned.currentPlanVersion());

        assertThrows(IllegalStateException.class, () ->
                svc.transition(10L, "m-1", MissionLifecycleState.COMPLETED, "BAD", "skip", "corr-1"));

        PlanVersionSnapshot v1 = svc.listVersions(10L, "m-1").get(0);
        svc.approvePlan(10L, "m-1", new ApprovePlanRequest(1, v1.planHash(), 600L, "ok", "corr-2"));
        svc.transition(10L, "m-1", MissionLifecycleState.READY, "READY", "provisioned", "corr-3");
        svc.transition(10L, "m-1", MissionLifecycleState.RUNNING, "START", "started", "corr-4");
        svc.transition(10L, "m-1", MissionLifecycleState.PAUSED, "PAUSE", "operator pause", "corr-5");
        assertEquals(MissionLifecycleState.PAUSED,
                svc.transition(10L, "m-1", MissionLifecycleState.PAUSED, "PAUSE", "repeat", "corr-5").state());

        // Simulate service restart: brand-new service instance reading ONLY from repositories
        MissionLifecycleService restarted = newService(recorder);
        assertEquals(MissionLifecycleState.PAUSED, restarted.getState(10L, "m-1").state());
        assertEquals(1, restarted.listVersions(10L, "m-1").size());
        assertTrue(restarted.listVersions(10L, "m-1").get(0).approved());

        restarted.transition(10L, "m-1", MissionLifecycleState.RUNNING, "RESUME", "resumed", "corr-6");
        restarted.transition(10L, "m-1", MissionLifecycleState.COMPLETED, "COMPLETE", "done", "corr-7");

        assertThrows(IllegalStateException.class, () ->
                restarted.transition(10L, "m-1", MissionLifecycleState.RUNNING, "RESTART", "no", "corr-8"));

        assertTrue(restarted.listAudit(10L, "m-1").size() >= 6);
        verify(recorder, atLeast(5)).record(any(WorkflowEventRecorder.RecordRequest.class));
    }

    @Test
    void versioningDiffRollbackAndApprovalInvalidationWorkSafely() {
        MissionLifecycleService svc = newService(null);
        svc.registerPlannedMission(10L, samplePlan("m-2", true, "eng-1", List.of()), 101L, "c1");
        PlanVersionSnapshot v1 = svc.listVersions(10L, "m-2").get(0);

        assertThrows(IllegalStateException.class, () ->
                svc.approvePlan(10L, "m-2", new ApprovePlanRequest(99, v1.planHash(), 60L, "stale", "c2")));
        assertThrows(IllegalStateException.class, () ->
                svc.approvePlan(10L, "m-2", new ApprovePlanRequest(1, "wrong-hash", 60L, "bad hash", "c2")));

        svc.approvePlan(10L, "m-2", new ApprovePlanRequest(1, v1.planHash(), 600L, "approved", "c2"));
        // Idempotent retry: duplicate approval does not create a second approval record
        svc.approvePlan(10L, "m-2", new ApprovePlanRequest(1, v1.planHash(), 600L, "retry", "c2"));
        assertEquals(1, approvalStore.size());

        MissionOrganizationPlan revised = samplePlan("m-2", true, "eng-2", List.of("prep"));
        PlanVersionSnapshot v2 = svc.revisePlan(10L, "m-2", new RevisePlanRequest(
                revised, "swap engineer", Set.of("t1"), Set.of(), "c3"
        ));
        assertEquals(2, v2.version());
        assertEquals(MissionLifecycleState.AWAITING_APPROVAL, svc.getState(10L, "m-2").state());
        assertTrue(approvalStore.values().stream().allMatch(a -> Boolean.TRUE.equals(a.getRevoked())),
                "MISSION_PLAN approval must be revoked when revised plan requires reapproval");

        PlanDiffResult diff = svc.compareVersions(10L, "m-2", 1, 2);
        assertEquals(List.of("t1"), diff.changedAgents());
        assertEquals(List.of("t1"), diff.changedDependencies());
        assertTrue(diff.requiresReapproval());
        assertEquals(List.of("t1"), diff.invalidatedApprovalTaskKeys());

        PlanVersionSnapshot v3 = svc.rollbackPlan(10L, "m-2", new RollbackPlanRequest(1, "revert", "c4"));
        assertEquals(3, v3.version());
        assertTrue(v3.rolledBack());
        assertEquals(1, v3.sourceVersion());
        assertEquals(3, svc.listVersions(10L, "m-2").size());
    }

    @Test
    void enforcesTenantIsolationApprovalExpiryAndGenerationFencedRecovery() {
        MissionLifecycleService svc = newService(null);
        svc.registerPlannedMission(10L, samplePlan("m-3", false, "eng-1", List.of()), 102L, "c1");

        assertThrows(UnauthorizedException.class, () -> svc.getState(99L, "m-3"));
        assertThrows(UnauthorizedException.class, () -> svc.listVersions(99L, "m-3"));
        assertThrows(UnauthorizedException.class, () -> svc.listAudit(99L, "m-3"));

        long now = System.currentTimeMillis();
        MissionApprovalRecord valid = new MissionApprovalRecord(
                "a1", 10L, "m-3", 102L, 1, "t1", "DEPLOY", "h1", 10L, now - 1000, now + 60_000, false
        );
        assertTrue(svc.isApprovalValid(valid, 10L, "m-3", 102L, 1, "t1", "DEPLOY", "h1", now));
        assertFalse(svc.isApprovalValid(valid, 10L, "m-3", 999L, 1, "t1", "DEPLOY", "h1", now));
        assertFalse(svc.isApprovalValid(valid, 99L, "m-3", 102L, 1, "t1", "DEPLOY", "h1", now));
        assertFalse(svc.isApprovalValid(valid, 10L, "m-3", 102L, 2, "t1", "DEPLOY", "h1", now));
        assertFalse(svc.isApprovalValid(valid, 10L, "m-3", 102L, 1, "t1", "DEPLOY", "bad", now));
        assertFalse(svc.isApprovalValid(valid, 10L, "m-3", 102L, 1, "t1", "DEPLOY", "h1", now + 120_000));

        RecoveryResult stale = svc.reconcileRecovery(10L, "m-3", 0L, Map.of("t1", "PENDING"), "c2");
        assertFalse(stale.accepted());

        RecoveryResult ok = svc.reconcileRecovery(10L, "m-3", 1L, Map.of("t1", "COMPLETED"), "c3");
        assertTrue(ok.accepted());
        assertEquals(2L, ok.generation());
        assertEquals(List.of("t1"), ok.preservedCompletedTasks());
        assertTrue(ok.eligibleRecoveryTasks().isEmpty());
    }

    @Test
    void synchronizesAllApplicableWorkflowStatusesAndPreventsTerminalRegressionAndStaleEvents() {
        MissionLifecycleService svc = newService(null);
        svc.registerPlannedMission(10L, samplePlan("m-sync", true, "eng-1", List.of()), 200L, "c1");

        // AWAITING_APPROVAL cannot bypass directly to RUNNING, but CAN be CANCELLED
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_TRANSITION_NOT_ALLOWED,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.RUNNING, 1L, "premature", "c2"));
        assertEquals(MissionLifecycleState.AWAITING_APPROVAL, svc.getState(10L, "m-sync").state());

        PlanVersionSnapshot v1 = svc.listVersions(10L, "m-sync").get(0);
        svc.approvePlan(10L, "m-sync", new ApprovePlanRequest(1, v1.planHash(), 600L, "ok", "c3"));

        // RUNNING -> PAUSED -> RUNNING -> COMPLETED with generation advancement
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.RUNNING, 2L, "started", "c4"));
        assertEquals(MissionLifecycleState.RUNNING, svc.getState(10L, "m-sync").state());
        assertEquals(2L, svc.getState(10L, "m-sync").generation());

        // Out-of-order stale generation ignored
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_STALE_GENERATION,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.PAUSED, 1L, "stale", "c5"));
        assertEquals(MissionLifecycleState.RUNNING, svc.getState(10L, "m-sync").state());

        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.PAUSED, 2L, "paused", "c6"));
        assertEquals(MissionLifecycleState.PAUSED, svc.getState(10L, "m-sync").state());

        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.RUNNING, 3L, "resumed", "c7"));
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.COMPLETED, 3L, "done", "c8"));
        assertEquals(MissionLifecycleState.COMPLETED, svc.getState(10L, "m-sync").state());

        // Duplicate terminal event is idempotent NOOP (no extra audit)
        int auditCount = svc.listAudit(10L, "m-sync").size();
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IDEMPOTENT_NOOP,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.COMPLETED, 3L, "dup", "c9"));
        assertEquals(auditCount, svc.listAudit(10L, "m-sync").size());

        // Terminal regression blocked
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_TERMINAL_STATE,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.RUNNING, 4L, "regress", "c10"));
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_TERMINAL_STATE,
                svc.syncFromWorkflowStatus(200L, com.orynx.orchestrator.workflow.WorkflowStatus.CANCELLED, 4L, "late-cancel", "c11"));
        assertEquals(MissionLifecycleState.COMPLETED, svc.getState(10L, "m-sync").state());

        // Unknown workflow returns MISSION_NOT_FOUND
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.MISSION_NOT_FOUND,
                svc.syncFromWorkflowStatus(9999L, com.orynx.orchestrator.workflow.WorkflowStatus.CANCELLED, 1L, "missing", "c12"));
    }

    @Test
    void synchronizesCancellationAndFailedAndRetriesOptimisticLockConflictsBoundedly() {
        MissionLifecycleService svc = newService(null);
        // HITL timeout cancellation from APPROVED (mirrors wf=15/exec=13 drift)
        svc.registerPlannedMission(10L, samplePlan("m-cancel", true, "eng-1", List.of()), 201L, "c1");
        PlanVersionSnapshot v1 = svc.listVersions(10L, "m-cancel").get(0);
        svc.approvePlan(10L, "m-cancel", new ApprovePlanRequest(1, v1.planHash(), 600L, "ok", "c2"));
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(201L, com.orynx.orchestrator.workflow.WorkflowStatus.CANCELLED, 1L, "HITL timeout", "c3"));
        assertEquals(MissionLifecycleState.CANCELLED, svc.getState(10L, "m-cancel").state());
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IDEMPOTENT_NOOP,
                svc.syncFromWorkflowStatus(201L, com.orynx.orchestrator.workflow.WorkflowStatus.CANCELLED, 1L, "dup", "c4"));
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_TERMINAL_STATE,
                svc.syncFromWorkflowStatus(201L, com.orynx.orchestrator.workflow.WorkflowStatus.PAUSED, 2L, "late-pause", "c5"));

        // FAILED synchronization
        svc.registerPlannedMission(10L, samplePlan("m-fail", false, "eng-1", List.of()), 202L, "c6");
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.UPDATED,
                svc.syncFromWorkflowStatus(202L, com.orynx.orchestrator.workflow.WorkflowStatus.FAILED, 1L, "task failed", "c7"));
        assertEquals(MissionLifecycleState.FAILED, svc.getState(10L, "m-fail").state());

        // Optimistic-lock conflict on attempt 1 reloads CANCELLED on attempt 2 (concurrent cancel vs complete)
        svc.registerPlannedMission(10L, samplePlan("m-race", false, "eng-1", List.of()), 203L, "c8");
        var raceRepo = mock(MissionEntityRepository.class);
        MissionEntity staleView = MissionEntity.builder().id(901L).missionId("m-race").userId(10L).workflowId(203L)
                .state(MissionLifecycleState.RUNNING).generation(1L).currentPlanVersion(1).build();
        MissionEntity freshCancelled = MissionEntity.builder().id(901L).missionId("m-race").userId(10L).workflowId(203L)
                .state(MissionLifecycleState.CANCELLED).generation(2L).currentPlanVersion(1).build();
        when(raceRepo.findFirstByWorkflowIdOrderByIdDesc(203L))
                .thenReturn(Optional.of(staleView))
                .thenReturn(Optional.of(freshCancelled));
        when(raceRepo.save(any(MissionEntity.class)))
                .thenThrow(new org.springframework.orm.ObjectOptimisticLockingFailureException(MissionEntity.class, 901L));
        MissionLifecycleService raceSvc = new MissionLifecycleService(raceRepo, versionRepo, approvalRepo, auditRepo, null);
        assertEquals(MissionLifecycleService.WorkflowSyncOutcome.IGNORED_TERMINAL_STATE,
                raceSvc.syncFromWorkflowStatus(203L, com.orynx.orchestrator.workflow.WorkflowStatus.COMPLETED, 2L, "race", "c9"));

        // Exhausted optimistic-lock retries propagate exception (never swallowed)
        var exhaustRepo = mock(MissionEntityRepository.class);
        when(exhaustRepo.findFirstByWorkflowIdOrderByIdDesc(204L)).thenAnswer(inv -> Optional.of(
                MissionEntity.builder().id(902L).missionId("m-exhaust").userId(10L).workflowId(204L)
                        .state(MissionLifecycleState.RUNNING).generation(1L).currentPlanVersion(1).build()
        ));
        when(exhaustRepo.save(any(MissionEntity.class)))
                .thenThrow(new org.springframework.orm.ObjectOptimisticLockingFailureException(MissionEntity.class, 902L));
        MissionLifecycleService exhaustSvc = new MissionLifecycleService(exhaustRepo, versionRepo, approvalRepo, auditRepo, null);
        assertThrows(org.springframework.orm.ObjectOptimisticLockingFailureException.class, () ->
                exhaustSvc.syncFromWorkflowStatus(204L, com.orynx.orchestrator.workflow.WorkflowStatus.COMPLETED, 1L, "exhaust", "c10"));
    }
}
