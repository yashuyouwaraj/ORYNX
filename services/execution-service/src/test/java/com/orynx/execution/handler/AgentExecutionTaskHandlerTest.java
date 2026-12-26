package com.orynx.execution.handler;

import com.orynx.execution.handler.AgentExecutionTaskHandler.ModelResponse;
import org.junit.jupiter.api.Test;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AgentExecutionTaskHandlerTest {

    private TaskHandlerContext baseContext(Map<String, Object> config, Map<String, Object> profile) {
        return TaskHandlerContext.builder()
                .workflowId(1L)
                .userId(10L)
                .runExecutionId(100L)
                .executionId("exec-100")
                .generation(1L)
                .taskKey("analyze")
                .taskName("Analyze mission data")
                .taskType("AGENT_EXECUTION")
                .attempt(1)
                .timeoutMs(5_000L)
                .agentKey("m1-analyst")
                .agentProfile(profile)
                .upstreamOutputs(Map.of("intake", Map.of("scope", "q4")))
                .executionMemory(Map.of("missionId", "m1"))
                .config(config)
                .build();
    }

    private Map<String, Object> activeProfile(Long userId, List<String> caps) {
        return Map.of(
                "userId", userId,
                "role", "ANALYST",
                "status", "ACTIVE",
                "allowedCapabilities", caps
        );
    }

    private String validModelBody(String jsonContent) {
        String escaped = jsonContent.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"choices\":[{\"message\":{\"content\":\"" + escaped + "\"}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"total_tokens\":30}}";
    }

    @Test
    void executesAutonomousAgentTaskWithUpstreamPropagationAndTokenUsage() {
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "meta/llama-3.1-8b-instruct",
                (url, key, model, prompt, timeoutMs) -> {
                    capturedPrompt.set(prompt);
                    return new ModelResponse(200, validModelBody(
                            "{\"status\":\"COMPLETED\",\"summary\":\"Q4 analyzed\",\"result\":{\"trend\":\"up\"},\"criteriaSatisfied\":[\"dataset_validated\"]}"
                    ));
                }
        );

        TaskHandlerResult res = handler.execute(baseContext(
                Map.of(
                        "prompt", "Analyze Q4 with api_key=supersecret999 and Bearer tok123456",
                        "requiredCapabilities", List.of("data.analyze"),
                        "acceptanceCriteria", List.of("dataset_validated")
                ),
                activeProfile(10L, List.of("data.analyze"))
        ));

        assertTrue(res.isSuccess());
        assertFalse(res.isPauseRequested());
        assertEquals("AUTONOMOUS_AGENT_MODEL", res.getOutput().get("executionMode"));
        assertEquals("Q4 analyzed", res.getOutput().get("summary"));
        assertEquals("m1-analyst", res.getOutput().get("agentKey"));
        assertNotNull(res.getOutput().get("tokenUsage"));

        // Verify secret redaction and upstream context propagation
        assertFalse(capturedPrompt.get().contains("supersecret999"));
        assertFalse(capturedPrompt.get().contains("tok123456"));
        assertTrue(capturedPrompt.get().contains("[REDACTED]"));
        assertTrue(capturedPrompt.get().contains("q4"));
    }

    @Test
    void rejectsMissingAgentUnknownAgentDisabledAgentAndCrossTenantExecution() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "m",
                (u, k, m, p, t) -> new ModelResponse(200, "{}")
        );

        TaskHandlerContext missingAgent = TaskHandlerContext.builder()
                .userId(10L).taskKey("t1").agentKey("").build();
        assertFalse(handler.execute(missingAgent).isSuccess());
        assertFalse(handler.execute(missingAgent).isRetryable());

        TaskHandlerContext unknownProfile = baseContext(Map.of(), Map.of());
        assertFalse(handler.execute(unknownProfile).isSuccess());
        assertFalse(handler.execute(unknownProfile).isRetryable());

        TaskHandlerContext disabled = baseContext(Map.of(), Map.of("userId", 10L, "status", "DISABLED"));
        assertFalse(handler.execute(disabled).isSuccess());
        assertFalse(handler.execute(disabled).isRetryable());

        TaskHandlerContext wrongTenant = baseContext(Map.of(), activeProfile(99L, List.of("data.analyze")));
        assertFalse(handler.execute(wrongTenant).isSuccess());
        assertFalse(handler.execute(wrongTenant).isRetryable());
    }

    @Test
    void rejectsUnauthorizedCapability() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "m",
                (u, k, m, p, t) -> new ModelResponse(200, "{}")
        );

        TaskHandlerResult res = handler.execute(baseContext(
                Map.of("requiredCapabilities", List.of("admin.deploy")),
                activeProfile(10L, List.of("data.analyze"))
        ));
        assertFalse(res.isSuccess());
        assertFalse(res.isRetryable());
        assertTrue(res.getErrorMessage().contains("admin.deploy"));
    }

    @Test
    void pausesSensitiveOperationsForHumanApprovalAndNeverSelfApproves() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "m",
                (u, k, m, p, t) -> {
                    throw new AssertionError("Model must NOT execute before human approval!");
                }
        );

        TaskHandlerResult paused = handler.execute(baseContext(
                Map.of("approvalCategory", "EXTERNAL_COMMUNICATION"),
                activeProfile(10L, List.of())
        ));
        assertTrue(paused.isSuccess());
        assertTrue(paused.isPauseRequested());
        assertNotNull(paused.getHumanWaitSpec());
        assertEquals("APPROVAL", paused.getHumanWaitSpec().getWaitType());
    }

    @Test
    void failsClosedWhenModelCredentialsMissing() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "", "m",
                (u, k, m, p, t) -> new ModelResponse(200, "{}")
        );
        TaskHandlerResult res = handler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
        assertFalse(res.isSuccess());
        assertFalse(res.isRetryable());
        assertTrue(res.getErrorMessage().contains("not configured"));
    }

    @Test
    void classifiesTimeoutsTransientHttpAndInvalidOrRejectedModelOutputs() {
        AgentExecutionTaskHandler timeoutHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> { throw new HttpTimeoutException("timed out"); }
        );
        TaskHandlerResult timeoutRes = timeoutHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
        assertFalse(timeoutRes.isSuccess());
        assertTrue(timeoutRes.isRetryable());

        AgentExecutionTaskHandler rateLimitHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(429, "rate limited")
        );
        assertTrue(rateLimitHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of()))).isRetryable());

        AgentExecutionTaskHandler badAuthHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(401, "bad key")
        );
        assertFalse(badAuthHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of()))).isRetryable());

        AgentExecutionTaskHandler unsatisfiedHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200, validModelBody(
                        "{\"status\":\"COMPLETED\",\"summary\":\"done\",\"criteriaSatisfied\":[]}"
                ))
        );
        TaskHandlerResult unsat = unsatisfiedHandler.execute(baseContext(
                Map.of("acceptanceCriteria", List.of("dataset_validated")),
                activeProfile(10L, List.of())
        ));
        assertFalse(unsat.isSuccess());
        assertTrue(unsat.isRetryable());
        assertTrue(unsat.getErrorMessage().contains("dataset_validated"));

        AgentExecutionTaskHandler invalidJsonHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200, validModelBody("not-json"))
        );
        assertFalse(invalidJsonHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of()))).isSuccess());
    }

    @Test
    void rejectsTruncatedLengthAndBlankModelResponsesExplicitly() {
        AgentExecutionTaskHandler truncatedHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200,
                        "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"{\\\"status\\\":\\\"COMPLETED\\\"\"}}]}")
        );
        TaskHandlerResult truncRes = truncatedHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
        assertFalse(truncRes.isSuccess());
        assertTrue(truncRes.isRetryable());
        assertTrue(truncRes.getErrorMessage().contains("finish_reason=length"));

        AgentExecutionTaskHandler emptyBodyHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200, "   ")
        );
        assertFalse(emptyBodyHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of()))).isSuccess());

        AgentExecutionTaskHandler blankContentHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"\"}}]}")
        );
        assertFalse(blankContentHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of()))).isSuccess());
    }

    @Test
    void circuitBreakerOpensAfterFiveTransientFailuresAndPermanentAuthErrorsDoNotTripIt() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        AgentExecutionTaskHandler breakerHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> {
                    int n = calls.incrementAndGet();
                    if (n <= 5) {
                        return new ModelResponse(429, "rate limited");
                    }
                    return new ModelResponse(200, validModelBody("{\"status\":\"COMPLETED\",\"summary\":\"ok\"}"));
                }
        );

        for (int i = 0; i < 5; i++) {
            TaskHandlerResult r = breakerHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
            assertFalse(r.isSuccess());
            assertTrue(r.isRetryable());
        }
        assertEquals(5, calls.get());

        // 6th call must fail fast without invoking the provider
        TaskHandlerResult openRes = breakerHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
        assertFalse(openRes.isSuccess());
        assertTrue(openRes.isRetryable());
        assertTrue(openRes.getErrorMessage().contains("circuit breaker"));
        assertEquals(5, calls.get());

        // Permanent 403 errors must not trip the transient circuit breaker
        AgentExecutionTaskHandler authHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(403, "forbidden")
        );
        for (int i = 0; i < 6; i++) {
            TaskHandlerResult r = authHandler.execute(baseContext(Map.of(), activeProfile(10L, List.of())));
            assertFalse(r.isSuccess());
            assertFalse(r.isRetryable());
            assertFalse(r.getErrorMessage().contains("circuit breaker"));
        }
    }

    @Test
    void rejectsMalformedArrayEntryColonSyntaxLikeExec10WithoutFabricatingCompletion() {
        AgentExecutionTaskHandler malformedHandler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200,
                        validModelBody("{\"status\":\"COMPLETED\",\"summary\":\"scoped\",\"criteriaSatisfied\":[\"scope_defined\":true]}"))
        );
        TaskHandlerResult res = malformedHandler.execute(baseContext(
                Map.of("acceptanceCriteria", List.of("scope_defined")),
                activeProfile(10L, List.of())
        ));
        assertFalse(res.isSuccess());
        assertTrue(res.isRetryable());
        assertTrue(res.getErrorMessage().contains("Invalid model JSON output"));
    }

    private TaskHandlerContext qualityReviewContext(int attempt, Map<String, Map<String, Object>> upstream) {
        return TaskHandlerContext.builder()
                .workflowId(19L)
                .userId(10L)
                .runExecutionId(1700L)
                .executionId("exec-1700")
                .generation(1L)
                .taskKey("quality_review")
                .taskName("Quality review")
                .taskType("AGENT_EXECUTION")
                .attempt(attempt)
                .timeoutMs(5_000L)
                .agentKey("m1-reviewer")
                .agentProfile(activeProfile(10L, List.of("quality.review")))
                .upstreamOutputs(upstream)
                .executionMemory(Map.of("missionId", "m1"))
                .config(Map.of(
                        "department", "QUALITY_ASSURANCE",
                        "acceptanceCriteria", List.of("all_criteria_satisfied", "no_unresolved_failures")
                ))
                .build();
    }

    @Test
    void acceptsValidCompleteQualityReviewOutputAndPersistsMandatoryFields() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> new ModelResponse(200, validModelBody(
                        "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"All upstream evidence verified\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"criteriaNotSatisfied\":[],\"criteriaUnevaluable\":[],\"findings\":[\"All 6 upstream tasks completed\"],\"unresolvedFailures\":[]}"
                ))
        );
        TaskHandlerResult res = handler.execute(qualityReviewContext(1, Map.of("security_review", Map.of("ok", true))));
        assertTrue(res.isSuccess());
        assertEquals("APPROVED", res.getOutput().get("reviewDecision"));
        assertEquals("All upstream evidence verified", res.getOutput().get("reasoningSummary"));
        assertEquals(List.of("all_criteria_satisfied", "no_unresolved_failures"), res.getOutput().get("criteriaSatisfied"));
        assertEquals(List.of("All 6 upstream tasks completed"), res.getOutput().get("findings"));
        assertEquals(List.of(), res.getOutput().get("unresolvedFailures"));
    }

    @Test
    void rejectsQualityReviewMissingNullWrongTypeUnresolvedFailuresAndOmittedCriteria() {
        List<String> invalidPayloads = List.of(
                // Missing criteriaSatisfied
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"findings\":[],\"unresolvedFailures\":[]}",
                // Null criteriaSatisfied
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":null,\"findings\":[],\"unresolvedFailures\":[]}",
                // Wrong type criteriaSatisfied
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":\"all_criteria_satisfied\",\"findings\":[],\"unresolvedFailures\":[]}",
                // Missing findings
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"unresolvedFailures\":[]}",
                // Wrong type findings
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"findings\":\"none\",\"unresolvedFailures\":[]}",
                // Missing unresolvedFailures
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"findings\":[]}",
                // Unresolved failures block completion even when APPROVED
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"findings\":[\"gap\"],\"unresolvedFailures\":[\"security_scan_failed\"]}",
                // Omitted criterion
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"criteriaSatisfied\":[\"all_criteria_satisfied\"],\"findings\":[],\"unresolvedFailures\":[]}",
                // Non-APPROVED decision blocks completion
                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"REWORK_REQUESTED\",\"reasoningSummary\":\"missing evidence\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"findings\":[],\"unresolvedFailures\":[]}"
        );
        for (String payload : invalidPayloads) {
            AgentExecutionTaskHandler h = new AgentExecutionTaskHandler(
                    "https://model.local/v1/chat/completions", "k", "m",
                    (u, k, m, p, t) -> new ModelResponse(200, validModelBody(payload))
            );
            TaskHandlerResult res = h.execute(qualityReviewContext(1, Map.of("intake", Map.of("ok", true))));
            assertFalse(res.isSuccess(), "Expected rejection for payload: " + payload);
            assertTrue(res.isRetryable(), "Expected retryable failure for payload: " + payload);
        }
    }

    @Test
    void feedsCorrectiveDiagnosticsIntoBoundedRetryAndPreservesSchemaFooterUnderLargeUpstream() {
        AtomicReference<String> secondPrompt = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger attemptCounter = new java.util.concurrent.atomic.AtomicInteger();
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "k", "m",
                (u, k, m, p, t) -> {
                    int n = attemptCounter.incrementAndGet();
                    if (n == 1) {
                        return new ModelResponse(200, validModelBody(
                                "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"ok\",\"findings\":[],\"unresolvedFailures\":[]}"
                        ));
                    }
                    secondPrompt.set(p);
                    return new ModelResponse(200, validModelBody(
                            "{\"status\":\"COMPLETED\",\"reviewDecision\":\"APPROVED\",\"reasoningSummary\":\"Corrected\",\"criteriaSatisfied\":[\"all_criteria_satisfied\",\"no_unresolved_failures\"],\"findings\":[\"verified\"],\"unresolvedFailures\":[]}"
                    ));
                }
        );

        String hugeUpstream = "x".repeat(20_000);
        TaskHandlerResult r1 = handler.execute(qualityReviewContext(1, Map.of("blob", Map.of("data", hugeUpstream))));
        assertFalse(r1.isSuccess());
        assertTrue(r1.getErrorMessage().contains("criteriaSatisfied"));

        TaskHandlerResult r2 = handler.execute(qualityReviewContext(2, Map.of("blob", Map.of("data", hugeUpstream))));
        assertTrue(r2.isSuccess());
        assertNotNull(secondPrompt.get());
        assertTrue(secondPrompt.get().contains("CORRECTION REQUIRED"));
        assertTrue(secondPrompt.get().contains("criteriaSatisfied"));
        assertTrue(secondPrompt.get().contains("unresolvedFailures"));
        assertTrue(secondPrompt.get().contains("reviewDecision"));
        assertTrue(secondPrompt.get().length() <= 16_000);
    }
}
