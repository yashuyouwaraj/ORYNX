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
}
