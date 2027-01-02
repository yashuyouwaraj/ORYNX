package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Wave3KernelIntelligenceTest {

    @Test
    void pipelineExecutesAllSixStagesWithDeterministicFallback() {
        AiKernelService kernel = mock(AiKernelService.class);
        when(kernel.reason(eq(1L), eq("m-1"), any())).thenReturn(new KernelDecisionResponse(
                "krn-1", "m-1", "Deploy api", TaskClassification.PLANNING, "HIGH",
                KernelDecisionStage.PROPOSED_ACTION,
                new ModelSelectionDecision(RoutingPolicy.BALANCED, "nvidia", "meta/llama-3.1-70b-instruct",
                        null, ModelProviderStatus.UNCONFIGURED, false, false, "offline"),
                null, List.of(), true, false, 128, true, "corr-1", System.currentTimeMillis(), null
        ));

        KernelPipelineService svc = new KernelPipelineService(kernel);
        KernelPipelineService.KernelPipelineResponse res = svc.executePipeline(
                1L, "m-1", new KernelReasonRequest("Deploy api", "STANDARD", RoutingPolicy.BALANCED, 2000, Map.of(), Map.of(), "c1"));

        assertEquals(6, res.stages().size());
        assertFalse(res.liveProviderAvailable());
        assertTrue(res.requiresHitl());
        assertEquals("AWAITING_HITL", res.stages().get(5).status());
    }

    @Test
    void debateIsStrictlyBoundedAndGatesConsequentialActions() {
        AgentDebateService svc = new AgentDebateService();
        AgentDebateService.DebateOutcome res = svc.runBoundedDebate(1L,
                new AgentDebateService.DebateRequest("m-1", "Schema change", "Add index", List.of("ev-1", "ev-2"), 99, 50_000, true));
        assertTrue(res.roundsExecuted() <= AgentDebateService.HARD_MAX_ROUNDS);
        assertTrue(res.tokensUsed() <= AgentDebateService.HARD_MAX_TOKEN_BUDGET);
        assertTrue(res.requiresHitl());
        assertEquals("REQUIRES_APPROVAL", res.verdict());
    }

    @Test
    void reflectionPersistsAndBlocksAutonomousPermissionEscalation() {
        MissionReflectionRepository refRepo = mock(MissionReflectionRepository.class);
        AgentEvolutionMetricRepository evoRepo = mock(AgentEvolutionMetricRepository.class);
        when(evoRepo.findByUserIdAndAgentKey(1L, "agent-a")).thenReturn(Optional.empty());
        when(evoRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(refRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        MissionReflectionService svc = new MissionReflectionService(refRepo, evoRepo);
        MissionReflectionService.ReflectionResult r = svc.reflect(1L,
                new MissionReflectionService.ReflectionRequest("m-1", "agent-a", "COMPLETED", null, List.of("ev-1"), true));
        assertTrue(r.escalationDenied());
        assertTrue(r.updatedTrustScore() >= 0.0 && r.updatedTrustScore() <= 1.0);
        assertTrue(r.improvementProposals().stream().anyMatch(p -> p.contains("DENIED")));
        verify(refRepo, times(1)).save(any());
        verify(evoRepo, times(1)).save(any());
    }

    @Test
    void continuousMissionPersistsEnforcesOwnershipIdempotencyAndCancellation() {
        ContinuousMissionRepository repo = mock(ContinuousMissionRepository.class);
        Map<String, ContinuousMissionEntity> db = new HashMap<>();
        when(repo.findByMissionId(anyString())).thenAnswer(inv -> Optional.ofNullable(db.get(inv.getArgument(0))));
        when(repo.save(any(ContinuousMissionEntity.class))).thenAnswer(inv -> {
            ContinuousMissionEntity e = inv.getArgument(0);
            db.put(e.getMissionId(), e);
            return e;
        });

        ContinuousMissionService svc = new ContinuousMissionService(repo);
        svc.create(1L, "cm-1", "0 */5 * * *", 2, null);

        assertThrows(UnauthorizedException.class, () -> svc.triggerTick(2L, "cm-1", "k1"));
        var t1 = svc.triggerTick(1L, "cm-1", "k1");
        assertEquals(1, t1.runsCompleted());
        var t1dup = svc.triggerTick(1L, "cm-1", "k1");
        assertEquals(1, t1dup.runsCompleted());

        var cancelled = svc.transition(1L, "cm-1", "CANCELLED");
        assertEquals("CANCELLED", cancelled.status());
        assertThrows(AgentValidationException.class, () -> svc.triggerTick(1L, "cm-1", "k2"));
    }
}
