package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import org.mockito.ArgumentCaptor;
import com.orynx.execution.handler.AgentExecutionTaskHandler;
import com.orynx.execution.handler.AgentExecutionTaskHandler.ModelResponse;
import com.orynx.execution.handler.HumanWaitTaskHandler;
import com.orynx.execution.handler.TaskHandlerRegistry;
import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.execution.workflow.event.dto.TaskExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase 3E: End-to-end multi-agent DAG integration test proving TaskHandlerRegistry
 * resolves AGENT_EXECUTION, DagExecutionCoordinator dispatches tasks in dependency order,
 * propagates upstream outputs across agents, pauses on HITL approvals, and propagates
 * reviewer rejection without fabricating completion.
 */
class MultiAgentDagIntegrationTest {

    private ThreadPoolTaskExecutor executor;
    private ExecutionEventProducer eventProducer;
    private TaskCheckpointService checkpointService;
    private Map<String, WorkflowTaskCheckpoint> checkpoints;

    @BeforeEach
    void setUp() {
        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("multi-agent-dag-");
        executor.initialize();

        eventProducer = mock(ExecutionEventProducer.class);
        checkpointService = mock(TaskCheckpointService.class);
        checkpoints = new ConcurrentHashMap<>();

        when(checkpointService.isOutboxConfigured()).thenReturn(false);
        when(checkpointService.loadCheckpointsByTaskKey(anyLong())).thenAnswer(inv -> Map.copyOf(checkpoints));
        when(checkpointService.markTaskRunning(anyLong(), anyString(), anyString(), anyString(),
                any(), any(), anyLong(), any(), anyInt())).thenAnswer(inv -> {
            String taskKey = inv.getArgument(1);
            WorkflowTaskCheckpoint existing = checkpoints.get(taskKey);
            if (existing != null && existing.getStatus() == TaskCheckpointStatus.COMPLETED) {
                return false;
            }
            checkpoints.put(taskKey, WorkflowTaskCheckpoint.builder()
                    .executionId(inv.getArgument(0))
                    .taskKey(taskKey)
                    .status(TaskCheckpointStatus.RUNNING)
                    .executionGeneration(inv.getArgument(6))
                    .build());
            return true;
        });
        doAnswer(inv -> {
            String taskKey = inv.getArgument(1);
            checkpoints.put(taskKey, WorkflowTaskCheckpoint.builder()
                    .executionId(inv.getArgument(0))
                    .taskKey(taskKey)
                    .status(inv.getArgument(6))
                    .executionGeneration(inv.getArgument(7))
                    .outputJson(inv.getArgument(10))
                    .build());
            return null;
        }).when(checkpointService).markTaskTerminal(anyLong(), anyString(), anyString(), anyString(),
                any(), any(), any(TaskCheckpointStatus.class), anyLong(), any(), anyInt(), any(), any());
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    private static String wrapModelJson(String content) {
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"choices\":[{\"message\":{\"content\":\"" + escaped + "\"}}],\"usage\":{\"prompt_tokens\":8,\"completion_tokens\":12,\"total_tokens\":20}}";
    }

    private DagExecutionCoordinator coordinator(AgentExecutionTaskHandler agentHandler) {
        TaskHandlerRegistry registry = new TaskHandlerRegistry(List.of(agentHandler, new HumanWaitTaskHandler()));
        assertThat(registry.supports("AGENT_EXECUTION")).isTrue();
        assertThat(registry.resolve("AGENT_EXECUTION")).isSameAs(agentHandler);
        DagExecutionProperties props = new DagExecutionProperties();
        props.setMaxPerWorkflowConcurrency(4);
        return new DagExecutionCoordinator(
                executor, props, registry, checkpointService, eventProducer,
                null, null, null, null, new ObjectMapper()
        );
    }

    private Map<String, Map<String, Object>> agentProfiles() {
        return Map.of(
                "m-researcher", Map.of("userId", 10L, "role", "RESEARCHER", "status", "ACTIVE", "allowedCapabilities", List.of("knowledge.read")),
                "m-analyst", Map.of("userId", 10L, "role", "ANALYST", "status", "ACTIVE", "allowedCapabilities", List.of("data.analyze")),
                "m-engineer", Map.of("userId", 10L, "role", "ENGINEER", "status", "ACTIVE", "allowedCapabilities", List.of("engineering.execute")),
                "m-reviewer", Map.of("userId", 10L, "role", "REVIEWER", "status", "ACTIVE", "allowedCapabilities", List.of("quality.review"))
        );
    }

    @Test
    void registryRejectsDuplicateAgentExecutionHandler() {
        AgentExecutionTaskHandler h1 = new AgentExecutionTaskHandler("https://m", "k", "m", (u, k, m, p, t) -> new ModelResponse(200, "{}"));
        AgentExecutionTaskHandler h2 = new AgentExecutionTaskHandler("https://m", "k", "m", (u, k, m, p, t) -> new ModelResponse(200, "{}"));
        assertThatThrownBy(() -> new TaskHandlerRegistry(List.of(h1, h2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate TaskHandler");
    }

    @Test
    void multiAgentMissionDagPropagatesOutputsInOrderAndCompletesOnlyAfterReview() {
        List<String> order = new CopyOnWriteArrayList<>();
        Map<String, String> capturedPrompts = new ConcurrentHashMap<>();

        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "meta/llama-3.1-8b-instruct",
                (url, key, model, prompt, timeoutMs) -> {
                    if (prompt.startsWith("You are ORYNX agent m-researcher ")) {
                        order.add("research");
                        capturedPrompts.put("research", prompt);
                        return new ModelResponse(200, wrapModelJson(
                                "{\"status\":\"COMPLETED\",\"summary\":\"Found cache bottleneck\",\"result\":{\"finding\":\"cache_bottleneck\"},\"criteriaSatisfied\":[\"sources_cited\"]}"
                        ));
                    } else if (prompt.startsWith("You are ORYNX agent m-analyst ")) {
                        order.add("analyze");
                        capturedPrompts.put("analyze", prompt);
                        return new ModelResponse(200, wrapModelJson(
                                "{\"status\":\"COMPLETED\",\"summary\":\"Recommend TTL cache\",\"result\":{\"rec\":\"add_ttl_cache\"},\"criteriaSatisfied\":[\"metrics_computed\"]}"
                        ));
                    } else if (prompt.startsWith("You are ORYNX agent m-engineer ")) {
                        order.add("engineer");
                        capturedPrompts.put("engineer", prompt);
                        return new ModelResponse(200, wrapModelJson(
                                "{\"status\":\"COMPLETED\",\"summary\":\"Implemented ttl=300s\",\"result\":{\"patch\":\"ttl=300s\"},\"criteriaSatisfied\":[\"artifact_produced\"]}"
                        ));
                    } else {
                        order.add("review");
                        capturedPrompts.put("review", prompt);
                        return new ModelResponse(200, wrapModelJson(
                                "{\"status\":\"COMPLETED\",\"summary\":\"Approved patch\",\"result\":{\"verdict\":\"PASS\"},\"criteriaSatisfied\":[\"all_criteria_satisfied\"]}"
                        ));
                    }
                }
        );

        DagExecutionCoordinator coord = coordinator(handler);
        try {
            List<TaskExecutionRequest> tasks = List.of(
                    TaskExecutionRequest.builder().taskKey("research").name("Research").taskType("AGENT_EXECUTION")
                            .agentKey("m-researcher").dependsOn(List.of()).executionOrder(1).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("knowledge.read"), "acceptanceCriteria", List.of("sources_cited"))).build(),
                    TaskExecutionRequest.builder().taskKey("analyze").name("Analyze").taskType("AGENT_EXECUTION")
                            .agentKey("m-analyst").dependsOn(List.of("research")).executionOrder(2).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("data.analyze"), "acceptanceCriteria", List.of("metrics_computed"))).build(),
                    TaskExecutionRequest.builder().taskKey("engineer").name("Engineer").taskType("AGENT_EXECUTION")
                            .agentKey("m-engineer").dependsOn(List.of("analyze")).executionOrder(3).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("engineering.execute"), "acceptanceCriteria", List.of("artifact_produced"))).build(),
                    TaskExecutionRequest.builder().taskKey("review").name("Review").taskType("AGENT_EXECUTION")
                            .agentKey("m-reviewer").dependsOn(List.of("engineer")).executionOrder(4).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("quality.review"), "acceptanceCriteria", List.of("all_criteria_satisfied"))).build()
            );

            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(501L).executionId(5001L).userId(10L).generation(1L)
                    .workflowName("Multi-Agent Mission").tasks(tasks)
                    .agents(agentProfiles())
                    .memory(Map.of("missionId", "m-501"))
                    .build();

            coord.executeDag(event, 10L, "worker-1");

            assertThat(order).containsExactly("research", "analyze", "engineer", "review");
            assertThat(capturedPrompts.get("analyze")).contains("cache_bottleneck");
            assertThat(capturedPrompts.get("engineer")).contains("add_ttl_cache");
            assertThat(capturedPrompts.get("review")).contains("ttl=300s");
            ArgumentCaptor<WorkflowCompletedEvent> cap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
            verify(eventProducer).publishWorkflowCompleted(cap.capture());
            assertThat(cap.getValue().isSuccess()).isTrue();
        } finally {
            coord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void reviewerRejectionFailsMissionWithoutEmittingCompletion() {
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "meta/llama-3.1-8b-instruct",
                (url, key, model, prompt, timeoutMs) -> {
                    if (prompt.contains("m-reviewer")) {
                        return new ModelResponse(200, wrapModelJson(
                                "{\"status\":\"REJECTED\",\"summary\":\"Acceptance criteria failed\"}"
                        ));
                    }
                    return new ModelResponse(200, wrapModelJson(
                            "{\"status\":\"COMPLETED\",\"summary\":\"Built\",\"criteriaSatisfied\":[\"artifact_produced\"]}"
                    ));
                }
        );

        DagExecutionCoordinator coord = coordinator(handler);
        try {
            List<TaskExecutionRequest> tasks = List.of(
                    TaskExecutionRequest.builder().taskKey("engineer").name("Engineer").taskType("AGENT_EXECUTION")
                            .agentKey("m-engineer").dependsOn(List.of()).executionOrder(1).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("engineering.execute"), "acceptanceCriteria", List.of("artifact_produced"))).build(),
                    TaskExecutionRequest.builder().taskKey("review").name("Review").taskType("AGENT_EXECUTION")
                            .agentKey("m-reviewer").dependsOn(List.of("engineer")).executionOrder(2).maxRetries(0)
                            .config(Map.of("requiredCapabilities", List.of("quality.review"))).build()
            );

            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(502L).executionId(5002L).userId(10L).generation(1L)
                    .workflowName("Rejected Mission").tasks(tasks)
                    .agents(agentProfiles())
                    .build();

            coord.executeDag(event, 10L, "worker-1");

            ArgumentCaptor<WorkflowCompletedEvent> cap = ArgumentCaptor.forClass(WorkflowCompletedEvent.class);
            verify(eventProducer).publishWorkflowCompleted(cap.capture());
            assertThat(cap.getValue().isSuccess()).isFalse();
        } finally {
            coord.shutdownTimeoutScheduler();
        }
    }

    @Test
    void approvalGatedAgentExecutionPausesWithoutInvokingModel() {
        AtomicInteger modelCalls = new AtomicInteger();
        AgentExecutionTaskHandler handler = new AgentExecutionTaskHandler(
                "https://model.local/v1/chat/completions", "test-key", "meta/llama-3.1-8b-instruct",
                (url, key, model, prompt, timeoutMs) -> {
                    modelCalls.incrementAndGet();
                    return new ModelResponse(200, "{}");
                }
        );

        DagExecutionCoordinator coord = coordinator(handler);
        try {
            List<TaskExecutionRequest> tasks = List.of(
                    TaskExecutionRequest.builder().taskKey("deploy").name("Deploy prod").taskType("AGENT_EXECUTION")
                            .agentKey("m-engineer").dependsOn(List.of()).executionOrder(1).maxRetries(0)
                            .config(Map.of("approvalCategory", "PRODUCTION_DEPLOYMENT")).build()
            );

            WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                    .workflowId(503L).executionId(5003L).userId(10L).generation(1L)
                    .workflowName("Gated Mission").tasks(tasks)
                    .agents(agentProfiles())
                    .build();

            coord.executeDag(event, 10L, "worker-1");

            assertThat(modelCalls.get()).isZero();
            verify(eventProducer).publishWorkflowExecutionPaused(any(WorkflowExecutionPausedEvent.class));
            verify(eventProducer, never()).publishWorkflowCompleted(any(WorkflowCompletedEvent.class));
        } finally {
            coord.shutdownTimeoutScheduler();
        }
    }
}
