package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentMessageRepository;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleService.WorkflowSyncOutcome;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.TaskStartedEvent;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase 11C: Deterministic concurrency, duplicate Kafka event delivery,
 * HITL approval race, delegation idempotency, and outbox atomicity tests.
 */
class Phase11CConcurrencyAndIdempotencyTest {

    private static MissionEntity copy(MissionEntity src) {
        return MissionEntity.builder()
                .id(src.getId())
                .missionId(src.getMissionId())
                .userId(src.getUserId())
                .workflowId(src.getWorkflowId())
                .state(src.getState())
                .currentPlanVersion(src.getCurrentPlanVersion())
                .executingPlanVersion(src.getExecutingPlanVersion())
                .generation(src.getGeneration())
                .lastReason(src.getLastReason())
                .version(src.getVersion())
                .createdAt(src.getCreatedAt())
                .updatedAt(src.getUpdatedAt())
                .build();
    }

    private record CasLifecycleHarness(
            MissionLifecycleService service,
            AtomicReference<MissionEntity> store,
            List<MissionAuditEventEntity> audits,
            Map<Long, MissionPlanVersionEntity> versions,
            Map<Long, MissionApprovalEntity> approvals
    ) {}

    private CasLifecycleHarness newCasHarness(MissionLifecycleState initialState, long initialGen, Long workflowId) {
        long now = System.currentTimeMillis();
        AtomicReference<MissionEntity> store = new AtomicReference<>(MissionEntity.builder()
                .id(1L)
                .missionId("m-p11c")
                .userId(10L)
                .workflowId(workflowId)
                .state(initialState)
                .currentPlanVersion(1)
                .generation(initialGen)
                .version(0L)
                .createdAt(now)
                .updatedAt(now)
                .build());
        List<MissionAuditEventEntity> audits = Collections.synchronizedList(new ArrayList<>());
        Map<Long, MissionPlanVersionEntity> versions = new ConcurrentHashMap<>();
        Map<Long, MissionApprovalEntity> approvals = new ConcurrentHashMap<>();
        AtomicLong seq = new AtomicLong(10);

        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        when(missionRepo.findByMissionId("m-p11c")).thenAnswer(i -> Optional.of(copy(store.get())));
        when(missionRepo.findFirstByWorkflowIdOrderByIdDesc(workflowId)).thenAnswer(i -> Optional.of(copy(store.get())));
        when(missionRepo.save(any(MissionEntity.class))).thenAnswer(i -> {
            MissionEntity incoming = i.getArgument(0);
            synchronized (store) {
                MissionEntity cur = store.get();
                long curVer = cur.getVersion() != null ? cur.getVersion() : 0L;
                long inVer = incoming.getVersion() != null ? incoming.getVersion() : 0L;
                if (curVer != inVer) {
                    throw new ObjectOptimisticLockingFailureException(MissionEntity.class, cur.getId());
                }
                MissionEntity next = copy(incoming);
                next.setVersion(curVer + 1);
                store.set(next);
                return copy(next);
            }
        });

        MissionPlanVersionRepository versionRepo = mock(MissionPlanVersionRepository.class);
        when(versionRepo.findByMissionRefIdOrderByVersionNumberAsc(1L))
                .thenAnswer(i -> versions.values().stream().sorted(Comparator.comparingInt(MissionPlanVersionEntity::getVersionNumber)).toList());
        when(versionRepo.findByMissionRefIdAndVersionNumber(eq(1L), anyInt()))
                .thenAnswer(i -> versions.values().stream().filter(v -> v.getVersionNumber().equals(i.getArgument(1))).findFirst());
        when(versionRepo.save(any(MissionPlanVersionEntity.class))).thenAnswer(i -> {
            MissionPlanVersionEntity v = i.getArgument(0);
            if (v.getId() == null) v.setId(seq.getAndIncrement());
            versions.put(v.getId(), v);
            return v;
        });

        MissionApprovalRepository approvalRepo = mock(MissionApprovalRepository.class);
        when(approvalRepo.save(any(MissionApprovalEntity.class))).thenAnswer(i -> {
            MissionApprovalEntity a = i.getArgument(0);
            if (a.getId() == null) a.setId(seq.getAndIncrement());
            approvals.put(a.getId(), a);
            return a;
        });
        when(approvalRepo.saveAll(anyList())).thenAnswer(i -> {
            List<MissionApprovalEntity> list = i.getArgument(0);
            for (MissionApprovalEntity a : list) {
                if (a.getId() == null) a.setId(seq.getAndIncrement());
                approvals.put(a.getId(), a);
            }
            return list;
        });
        when(approvalRepo.findByMissionRefIdAndTaskKeyInAndRevokedFalse(eq(1L), anyCollection()))
                .thenAnswer(i -> {
                    Collection<String> keys = i.getArgument(1);
                    return approvals.values().stream()
                            .filter(a -> keys.contains(a.getTaskKey()) && !Boolean.TRUE.equals(a.getRevoked()))
                            .toList();
                });

        MissionAuditEventRepository auditRepo = mock(MissionAuditEventRepository.class);
        when(auditRepo.save(any(MissionAuditEventEntity.class))).thenAnswer(i -> {
            MissionAuditEventEntity a = i.getArgument(0);
            if (a.getId() == null) a.setId(seq.getAndIncrement());
            audits.add(a);
            return a;
        });

        MissionLifecycleService svc = new MissionLifecycleService(missionRepo, versionRepo, approvalRepo, auditRepo, null);
        return new CasLifecycleHarness(svc, store, audits, versions, approvals);
    }

    @Test
    void concurrentCancelVsCompleteConvergesToSingleTerminalStateWithoutRegression() throws Exception {
        CasLifecycleHarness h = newCasHarness(MissionLifecycleState.RUNNING, 1L, 300L);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<WorkflowSyncOutcome> fCancel = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return h.service().syncFromWorkflowStatus(300L, WorkflowStatus.CANCELLED, 1L, "cancel", "c1");
            });
            Future<WorkflowSyncOutcome> fComplete = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return h.service().syncFromWorkflowStatus(300L, WorkflowStatus.COMPLETED, 1L, "complete", "c2");
            });

            WorkflowSyncOutcome o1 = fCancel.get(5, TimeUnit.SECONDS);
            WorkflowSyncOutcome o2 = fComplete.get(5, TimeUnit.SECONDS);

            assertTrue(Set.of(o1, o2).contains(WorkflowSyncOutcome.UPDATED));
            assertTrue(Set.of(o1, o2).contains(WorkflowSyncOutcome.IGNORED_TERMINAL_STATE));
            assertTrue(h.store().get().getState() == MissionLifecycleState.CANCELLED
                    || h.store().get().getState() == MissionLifecycleState.COMPLETED);
            assertEquals(1, h.audits().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCancelVsPauseAndCancelVsResumeNeverRegressCancelled() throws Exception {
        CasLifecycleHarness h1 = newCasHarness(MissionLifecycleState.RUNNING, 1L, 301L);
        CyclicBarrier b1 = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<WorkflowSyncOutcome> fCancel = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                return h1.service().syncFromWorkflowStatus(301L, WorkflowStatus.CANCELLED, 2L, "cancel", "c1");
            });
            Future<WorkflowSyncOutcome> fPause = pool.submit(() -> {
                b1.await(5, TimeUnit.SECONDS);
                return h1.service().syncFromWorkflowStatus(301L, WorkflowStatus.PAUSED, 1L, "stale-pause", "c2");
            });
            fCancel.get(5, TimeUnit.SECONDS);
            fPause.get(5, TimeUnit.SECONDS);
            assertEquals(MissionLifecycleState.CANCELLED, h1.store().get().getState());

            // Late RESUME (RUNNING) after CANCELLED must never un-cancel
            assertEquals(WorkflowSyncOutcome.IGNORED_TERMINAL_STATE,
                    h1.service().syncFromWorkflowStatus(301L, WorkflowStatus.RUNNING, 3L, "late-resume", "c3"));
            assertEquals(MissionLifecycleState.CANCELLED, h1.store().get().getState());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDuplicateCancelAndCompleteEmitSingleTransitionAndAudit() throws Exception {
        CasLifecycleHarness h = newCasHarness(MissionLifecycleState.RUNNING, 1L, 302L);
        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<WorkflowSyncOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return h.service().syncFromWorkflowStatus(302L, WorkflowStatus.CANCELLED, 1L, "dup-cancel", "c" + idx);
                }));
            }
            int updated = 0;
            int noops = 0;
            for (Future<WorkflowSyncOutcome> f : futures) {
                WorkflowSyncOutcome o = f.get(5, TimeUnit.SECONDS);
                if (o == WorkflowSyncOutcome.UPDATED) updated++;
                if (o == WorkflowSyncOutcome.IDEMPOTENT_NOOP) noops++;
            }
            assertEquals(1, updated);
            assertEquals(threads - 1, noops);
            assertEquals(1, h.audits().size());
            assertEquals(MissionLifecycleState.CANCELLED, h.store().get().getState());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void duplicateAndStaleKafkaEventsAreIdempotentInExecutionEventConsumer() {
        Workflow wf = Workflow.builder().id(400L).name("wf-400").status(WorkflowStatus.RUNNING).build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(4000L).workflow(wf).status(WorkflowStatus.RUNNING).executionGeneration(2L).build();
        WorkflowTask task = WorkflowTask.builder()
                .id(40000L).workflow(wf).taskKey("t1").name("Task 1").executionOrder(1).status(TaskStatus.PENDING).build();

        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowTaskRepository taskRepo = mock(WorkflowTaskRepository.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        when(wfRepo.findById(400L)).thenReturn(Optional.of(wf));
        when(wfRepo.findByIdForUpdate(400L)).thenReturn(Optional.of(wf));
        when(taskRepo.findByWorkflowIdAndTaskKey(400L, "t1")).thenReturn(Optional.of(task));
        when(execRepo.findFirstByWorkflowIdOrderByStartedAtDesc(400L)).thenReturn(Optional.of(exec));
        when(execRepo.findById(4000L)).thenReturn(Optional.of(exec));
        when(execRepo.findByIdAndWorkflowId(4000L, 400L)).thenReturn(Optional.of(exec));
        when(execRepo.countByWorkflowIdAndStatusIn(eq(400L), anyList())).thenReturn(0L);

        ExecutionEventConsumer consumer = new ExecutionEventConsumer(wfRepo, taskRepo, execRepo);

        // Duplicate TaskStartedEvent
        TaskStartedEvent ts = new TaskStartedEvent();
        ts.setWorkflowId(400L);
        ts.setTaskKey("t1");
        ts.setGeneration(2L);
        ts.setEventId("ts-1");
        consumer.consumeTaskStarted(ts);
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        consumer.consumeTaskStarted(ts);
        verify(taskRepo, times(1)).save(task);

        // Duplicate TaskCompletedEvent
        TaskCompletedEvent tc = new TaskCompletedEvent();
        tc.setWorkflowId(400L);
        tc.setTaskKey("t1");
        tc.setExecutionOrder(1);
        tc.setSuccess(true);
        tc.setGeneration(2L);
        tc.setOutputJson("{\"ok\":true}");
        tc.setEventId("tc-1");
        consumer.consumeTaskCompleted(tc);
        assertEquals(TaskStatus.COMPLETED, task.getStatus());
        consumer.consumeTaskCompleted(tc);
        assertEquals(TaskStatus.COMPLETED, task.getStatus());

        // Stale-generation WorkflowCompletedEvent (gen=1 < exec gen=2) must NOT overwrite RUNNING
        WorkflowCompletedEvent staleWf = WorkflowCompletedEvent.builder()
                .workflowId(400L).executionId(4000L).success(false).generation(1L).eventId("wf-stale").build();
        consumer.consumeWorkflowCompleted(staleWf);
        assertEquals(WorkflowStatus.RUNNING, exec.getStatus());

        // Valid WorkflowCompletedEvent -> COMPLETED, duplicate suppressed
        WorkflowCompletedEvent validWf = WorkflowCompletedEvent.builder()
                .workflowId(400L).executionId(4000L).success(true).generation(2L).eventId("wf-ok").build();
        consumer.consumeWorkflowCompleted(validWf);
        assertEquals(WorkflowStatus.COMPLETED, exec.getStatus());
        assertEquals(WorkflowStatus.COMPLETED, wf.getStatus());

        WorkflowCompletedEvent lateFail = WorkflowCompletedEvent.builder()
                .workflowId(400L).executionId(4000L).success(false).generation(2L).eventId("wf-fail-late").build();
        consumer.consumeWorkflowCompleted(lateFail);
        assertEquals(WorkflowStatus.COMPLETED, exec.getStatus());
        assertEquals(WorkflowStatus.COMPLETED, wf.getStatus());
    }

    @Test
    void concurrentDuplicateDelegationsPersistOnceAndOutboxFailurePropagatesForRollback() throws Exception {
        AgentRepository agentRepo = mock(AgentRepository.class);
        AgentMessageRepository msgRepo = mock(AgentMessageRepository.class);
        OrganizationalMemoryService memSvc = mock(OrganizationalMemoryService.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        when(outbox.isWriteEnabled()).thenReturn(true);

        Agent sender = Agent.builder().userId(10L).agentKey("coord").status(AgentStatus.ACTIVE).allowedCapabilitiesJson("[]").build();
        Agent recip = Agent.builder().userId(10L).agentKey("res").status(AgentStatus.ACTIVE).allowedCapabilitiesJson("[]").build();
        when(agentRepo.findByUserIdAndAgentKey(10L, "coord")).thenReturn(Optional.of(sender));
        when(agentRepo.findByUserIdAndAgentKey(10L, "res")).thenReturn(Optional.of(recip));

        ConcurrentHashMap<String, Boolean> insertedKeys = new ConcurrentHashMap<>();
        when(msgRepo.insertIfAbsent(anyLong(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
                anyString(), anyString(), anyString(), anyString(), any(), anyString(), anyLong()))
                .thenAnswer(i -> insertedKeys.putIfAbsent(i.getArgument(11), Boolean.TRUE) == null ? 1 : 0);

        MissionCoordinationService svc = new MissionCoordinationService(agentRepo, msgRepo, memSvc, null, null, null, outbox);
        DelegationRequest req = new DelegationRequest(
                10L, "m-p11c", 20L, 18L, "intake", "research", "coord", "res",
                DelegationMessageType.CONTEXT_HANDOFF, List.of(), Map.of(), Map.of(),
                Map.of("k", "v"), "corr-1", 0, 3, System.currentTimeMillis() + 60_000, 0, 2
        );

        int threads = 4;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<DelegationRecord>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return svc.delegate(10L, req);
                }));
            }
            int accepted = 0;
            int duplicates = 0;
            for (Future<DelegationRecord> f : futures) {
                DelegationRecord rec = f.get(5, TimeUnit.SECONDS);
                if (rec.accepted()) accepted++;
                else if (rec.reason().contains("Duplicate")) duplicates++;
            }
            assertEquals(1, accepted);
            assertEquals(threads - 1, duplicates);
            assertEquals(1, insertedKeys.size());
            verify(outbox, times(1)).enqueue(anyString(), eq(20L), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        } finally {
            pool.shutdownNow();
        }

        // Cross-tenant delegation rejected
        assertThrows(UnauthorizedException.class, () -> svc.delegate(99L, req));

        // Outbox failure must propagate out of @Transactional delegate() so DB rolls back atomically
        doThrow(new RuntimeException("outbox write failed"))
                .when(outbox).enqueue(anyString(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), any());
        DelegationRequest distinctReq = new DelegationRequest(
                10L, "m-p11c", 20L, 18L, "intake", "strategy", "coord", "res",
                DelegationMessageType.CONTEXT_HANDOFF, List.of(), Map.of(), Map.of(),
                Map.of("k", "v"), "corr-2", 0, 3, System.currentTimeMillis() + 60_000, 0, 2
        );
        assertThrows(RuntimeException.class, () -> svc.delegate(10L, distinctReq));
    }
}
