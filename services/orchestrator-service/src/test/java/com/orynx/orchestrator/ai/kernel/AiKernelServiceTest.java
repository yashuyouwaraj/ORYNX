package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.agent.org.MissionIntelligenceService;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionOrganizationService;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiKernelServiceTest {

    private MissionIntelligenceService intelligenceService;
    private MissionOrganizationService organizationService;
    private ModelRouter unconfiguredRouter;
    private ModelRouter configuredRouter;
    private AiKernelService kernelService;

    @BeforeEach
    void setUp() {
        intelligenceService = mock(MissionIntelligenceService.class);
        organizationService = mock(MissionOrganizationService.class);
        when(organizationService.redactSecretsForModel(anyString())).thenAnswer(inv -> {
            String s = inv.getArgument(0);
            return s.replaceAll("(?i)Bearer\\s+\\S+", "[REDACTED]");
        });
        unconfiguredRouter = new ModelRouter("", organizationService);
        configuredRouter = new ModelRouter("nvapi-test-key-present", organizationService);
        kernelService = new AiKernelService(configuredRouter, intelligenceService, organizationService);
    }

    @Test
    void reportsHonestUnconfiguredProviderStatusWhenKeyMissing() {
        ModelSelectionDecision decision = unconfiguredRouter.selectModel(new ModelSelectionRequest(
                null, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null
        ));
        assertEquals(RoutingPolicy.REASONING, decision.resolvedPolicy());
        assertEquals(ModelProviderStatus.UNCONFIGURED, decision.providerStatus());
        assertFalse(decision.liveProviderConfigured());
    }

    @Test
    void selectsAllRoutingPoliciesAndOpensCircuitAfterRepeatedFailures() {
        assertEquals(RoutingPolicy.FAST, configuredRouter.selectModel(new ModelSelectionRequest(
                null, TaskClassification.ANALYSIS, "SIMPLE", 1024, false, true, null)).resolvedPolicy());
        assertEquals(RoutingPolicy.CODE, configuredRouter.selectModel(new ModelSelectionRequest(
                null, TaskClassification.CODE_GENERATION, "STANDARD", 2048, true, false, null)).resolvedPolicy());
        assertEquals(RoutingPolicy.LONG_CONTEXT, configuredRouter.selectModel(new ModelSelectionRequest(
                null, TaskClassification.ANALYSIS, "STANDARD", 64_000, false, false, null)).resolvedPolicy());
        assertEquals(RoutingPolicy.BALANCED, configuredRouter.selectModel(new ModelSelectionRequest(
                null, TaskClassification.ANALYSIS, "STANDARD", 4096, false, false, null)).resolvedPolicy());

        // Trigger circuit breaker on deepseek-r1
        String modelId = "deepseek-ai/deepseek-r1";
        configuredRouter.recordFailure(modelId);
        configuredRouter.recordFailure(modelId);
        configuredRouter.recordFailure(modelId);
        assertTrue(configuredRouter.isCircuitOpen(modelId, System.currentTimeMillis()));

        ModelSelectionDecision fallback = configuredRouter.selectModel(new ModelSelectionRequest(
                RoutingPolicy.REASONING, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null
        ));
        assertTrue(fallback.fallbackSelected());
        assertEquals(RoutingPolicy.FALLBACK, fallback.resolvedPolicy());

        configuredRouter.recordSuccess(modelId);
        assertFalse(configuredRouter.isCircuitOpen(modelId, System.currentTimeMillis()));
    }

    @Test
    void invokeWithResiliencePreventsRetryStormOnAuthErrorAndFallsBackOnTimeout() {
        ModelSelectionDecision sel = configuredRouter.selectModel(new ModelSelectionRequest(
                RoutingPolicy.BALANCED, TaskClassification.ANALYSIS, "STANDARD", 2048, false, false, null
        ));

        // AUTH_ERROR must NOT retry or fallback
        AtomicInteger authCalls = new AtomicInteger();
        ModelInvocationResult authFail = configuredRouter.invokeWithResilience(
                sel, "c-auth", 2,
                () -> {
                    authCalls.incrementAndGet();
                    throw new RuntimeException("401 Unauthorized Bearer secret-nvapi-tok");
                },
                () -> "should-not-run"
        );
        assertFalse(authFail.success());
        assertEquals(ProviderFailureType.AUTH_ERROR, authFail.failureType());
        assertEquals(1, authCalls.get());
        assertFalse(authFail.fallbackUsed());
        assertFalse(authFail.errorMessage().contains("secret-nvapi-tok"));

        // TIMEOUT retries boundedly then falls back
        AtomicInteger primaryCalls = new AtomicInteger();
        ModelInvocationResult recovered = configuredRouter.invokeWithResilience(
                sel, "c-to", 1,
                () -> {
                    primaryCalls.incrementAndGet();
                    throw new RuntimeException("request timed out");
                },
                () -> "{\"ok\":true}"
        );
        assertTrue(recovered.success());
        assertTrue(recovered.fallbackUsed());
        assertEquals(2, primaryCalls.get());
        assertEquals("{\"ok\":true}", recovered.output());
    }

    @Test
    void reasonRedactsSecretsClassifiesRiskEnforcesTenantAndDelegatesToMissionIntelligence() {
        assertThrows(UnauthorizedException.class, () -> kernelService.reason(0L, "m-7",
                new KernelReasonRequest("deploy", "STANDARD", null, 2048, Map.of(), Map.of(), "c1")));

        MissionIntelligenceContext ctx = new MissionIntelligenceContext(
                "m-7", 10L, "deploy", "ok", 1, "h1", MissionLifecycleState.RUNNING, "IN_PROGRESS",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), Map.of(), List.of(), List.of(), List.of(), true, 256
        );
        when(intelligenceService.assess(eq(10L), eq("m-7"), any())).thenReturn(
                new MissionIntelligenceAssessResponse(ctx, "IN_PROGRESS", List.of(), false, false, "ASSESSMENT", 1L)
        );

        KernelDecisionResponse res = kernelService.reason(10L, "m-7", new KernelReasonRequest(
                "Delete production credentials Bearer super-secret-key", "COMPLEX",
                null, 4096, Map.of(), Map.of(), "corr-7"
        ));
        assertEquals("CRITICAL", res.riskLevel());
        assertEquals(KernelDecisionStage.PROPOSED_ACTION, res.stage());
        assertTrue(res.requiresHumanApproval());
        assertFalse(res.authorizesSensitiveOperations());
        assertTrue(res.secretsRedacted());
        assertFalse(res.redactedIntent().contains("super-secret-key"));
        assertEquals(256, res.contextBytes());
        verify(intelligenceService).assess(eq(10L), eq("m-7"), any());
    }
}
