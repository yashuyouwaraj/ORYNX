package com.orynx.execution.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.workflow.event.WorkflowExecutionRequestEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 72: Verifies per-task memory scoping in {@link DagExecutionCoordinator#resolveTaskMemory}
 * and {@code {{memory.<path>}}} resolution across ORG/WORKFLOW/AGENT/EXECUTION scopes without
 * cross-agent leakage or breaking unassigned tasks.
 */
class Step72AgentAndExecutionMemoryResolutionTest {

    @Test
    void resolveTaskMemoryIsolatesAgentsAndPreservesPrecedence() {
        // Base snapshot already carries ORG < WORKFLOW < EXECUTION (e.g., "env" from EXECUTION, "wfKey" from WORKFLOW)
        Map<String, Object> baseMemory = Map.of(
                "env", "exec-override",
                "wfKey", "from-workflow",
                "orgKey", "from-org"
        );
        // Agent memories exclude EXECUTION-overridden keys ("env"), while overriding WORKFLOW ("wfKey") and adding agent-specific keys
        Map<String, Map<String, Object>> agentMemories = Map.of(
                "agent-a", Map.of("wfKey", "from-agent-a", "persona", "researcher"),
                "agent-b", Map.of("persona", "reviewer")
        );

        // Task assigned to agent-a sees EXECUTION > AGENT > WORKFLOW > ORG and never sees agent-b
        Map<String, Object> memA = DagExecutionCoordinator.resolveTaskMemory(baseMemory, agentMemories, "agent-a");
        assertThat(memA)
                .containsEntry("env", "exec-override")
                .containsEntry("wfKey", "from-agent-a")
                .containsEntry("orgKey", "from-org")
                .containsEntry("persona", "researcher");

        // Task assigned to agent-b sees its own persona and workflow's wfKey
        Map<String, Object> memB = DagExecutionCoordinator.resolveTaskMemory(baseMemory, agentMemories, "agent-b");
        assertThat(memB)
                .containsEntry("env", "exec-override")
                .containsEntry("wfKey", "from-workflow")
                .containsEntry("persona", "reviewer");

        // Unassigned task or unknown agentKey sees only baseMemory (no agent leakage)
        Map<String, Object> memUnassigned = DagExecutionCoordinator.resolveTaskMemory(baseMemory, agentMemories, null);
        assertThat(memUnassigned).isSameAs(baseMemory).doesNotContainKey("persona");

        Map<String, Object> memUnknown = DagExecutionCoordinator.resolveTaskMemory(baseMemory, agentMemories, "agent-unknown");
        assertThat(memUnknown).isSameAs(baseMemory).doesNotContainKey("persona");
    }

    @Test
    void dataflowAndConditionsResolvePerTaskAgentAndExecutionMemory() {
        Map<String, Object> baseMemory = Map.of("runMode", "canary");
        Map<String, Map<String, Object>> agentMemories = Map.of(
                "researcher-1", Map.of("profile", Map.of("role", "research")),
                "reviewer-1", Map.of("profile", Map.of("role", "review"))
        );

        Map<String, Object> researcherMem = DagExecutionCoordinator.resolveTaskMemory(
                baseMemory, agentMemories, "researcher-1"
        );
        Map<String, Object> resolvedCfg = DagDataflowResolver.resolveConfig(
                Map.of("mode", "{{memory.runMode}}", "role", "{{memory.profile.role}}"),
                Set.of(),
                Map.of(),
                Map.of(),
                researcherMem
        );
        assertThat(resolvedCfg)
                .containsEntry("mode", "canary")
                .containsEntry("role", "research");

        // Condition evaluates against per-task memory
        boolean matches = DagConditionEvaluator.evaluate(
                Map.of("left", "{{memory.profile.role}}", "operator", "EQ", "right", "research"),
                Set.of(),
                Map.of(),
                Map.of(),
                researcherMem
        );
        assertThat(matches).isTrue();

        // Unassigned task cannot resolve agent-only memory key
        Map<String, Object> unassignedMem = DagExecutionCoordinator.resolveTaskMemory(
                baseMemory, agentMemories, null
        );
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("role", "{{memory.profile.role}}"),
                Set.of(),
                Map.of(),
                Map.of(),
                unassignedMem
        )).isInstanceOf(DagDataflowResolver.DataflowResolutionException.class);
    }

    @Test
    void legacyWorkflowExecutionRequestEventWithoutAgentMemoriesDeserializesCleanly() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String legacyJson = "{\"workflowId\":1,\"executionId\":2,\"generation\":1,\"memory\":{\"env\":\"prod\"}}";
        WorkflowExecutionRequestEvent event = mapper.readValue(legacyJson, WorkflowExecutionRequestEvent.class);
        assertThat(event.getMemory()).containsEntry("env", "prod");
        assertThat(event.getAgentMemories()).isNull();
        assertThat(DagExecutionCoordinator.resolveTaskMemory(event.getMemory(), event.getAgentMemories(), "agent-a"))
                .containsEntry("env", "prod");
    }
}
