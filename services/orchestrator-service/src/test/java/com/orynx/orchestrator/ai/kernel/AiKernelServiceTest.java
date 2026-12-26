package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.agent.org.MissionIntelligenceService;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionOrganizationService;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.ModelPolicyCheckRequest;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.ModelPolicyCheckResponse;
import com.orynx.orchestrator.enterprise.EnterpriseService;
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

    @Test
    void invokeGovernedEnforcesEnterprisePolicyFallbackAndFailClosed() {
        EnterpriseService enterpriseService = mock(EnterpriseService.class);
        AiKernelService governedKernel = new AiKernelService(configuredRouter, intelligenceService, organizationService, enterpriseService);

        // Disallowed primary + disallowed fallback -> rejected BEFORE provider executes
        when(enterpriseService.evaluateModelPolicy(eq(10L), eq("acme"), any(ModelPolicyCheckRequest.class)))
                .thenReturn(new ModelPolicyCheckResponse(false, "DENY_MODEL", "Model prohibited"));
        AtomicInteger calls = new AtomicInteger();
        assertThrows(UnauthorizedException.class, () -> governedKernel.invokeGoverned(
                10L, "acme", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.REASONING, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null),
                0L, "corr-deny", 1,
                () -> { calls.incrementAndGet(); return "bad"; },
                () -> { calls.incrementAndGet(); return "bad-fb"; }
        ));
        assertEquals(0, calls.get());
        verify(enterpriseService).recordKernelAudit(eq(10L), eq("acme"), eq("KERNEL_POLICY_DENIED"), anyString(), eq("DENIED"), eq("DENY_MODEL"), eq("corr-deny"));

        // Primary denied, fallback permitted -> routes to fallback inside org policy and records usage + audit
        when(enterpriseService.evaluateModelPolicy(eq(10L), eq("acme"), any(ModelPolicyCheckRequest.class)))
                .thenAnswer(inv -> {
                    ModelPolicyCheckRequest r = inv.getArgument(2);
                    if ("meta/llama-3.1-8b-instruct".equals(r.modelId())) {
                        return new ModelPolicyCheckResponse(true, "ALLOW", "Fallback allowed");
                    }
                    return new ModelPolicyCheckResponse(false, "DENY_MODEL", "Primary denied");
                });
        AtomicInteger primaryCalls = new AtomicInteger();
        ModelInvocationResult fbRes = governedKernel.invokeGoverned(
                10L, "acme", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.REASONING, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null),
                0L, "corr-fb", 1,
                () -> { primaryCalls.incrementAndGet(); return "should-not-run"; },
                () -> "{\"fallback\":\"ok\"}"
        );
        assertTrue(fbRes.success());
        assertTrue(fbRes.fallbackUsed());
        assertEquals("meta/llama-3.1-8b-instruct", fbRes.modelId());
        assertEquals(0, primaryCalls.get());
        verify(enterpriseService).recordUsage(eq(10L), eq("acme"), any());
        verify(enterpriseService).recordKernelAudit(eq(10L), eq("acme"), eq("KERNEL_MODEL_INVOKED"), eq("meta/llama-3.1-8b-instruct"), eq("SUCCESS"), eq("ALLOW_FALLBACK"), eq("corr-fb"));

        // Policy lookup failure -> fails closed before provider invocation
        when(enterpriseService.evaluateModelPolicy(eq(10L), eq("broken"), any()))
                .thenThrow(new RuntimeException("db unavailable"));
        AtomicInteger brokenCalls = new AtomicInteger();
        assertThrows(UnauthorizedException.class, () -> governedKernel.invokeGoverned(
                10L, "broken", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.FAST, TaskClassification.ANALYSIS, "SIMPLE", 1024, false, true, null),
                0L, "corr-err", 1,
                () -> { brokenCalls.incrementAndGet(); return "never"; },
                null
        ));
        assertEquals(0, brokenCalls.get());

        // Missing enterpriseService bean -> fails closed
        assertThrows(UnauthorizedException.class, () -> kernelService.invokeGoverned(
                10L, "acme", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.FAST, TaskClassification.ANALYSIS, "SIMPLE", 1024, false, true, null),
                0L, "corr-null", 1,
                () -> { brokenCalls.incrementAndGet(); return "never"; },
                null
        ));
        assertEquals(0, brokenCalls.get());
    }
}
