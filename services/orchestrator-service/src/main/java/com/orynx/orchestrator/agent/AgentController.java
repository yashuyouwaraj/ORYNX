package com.orynx.orchestrator.agent;

import com.orynx.orchestrator.agent.dto.AgentMessageResponse;
import com.orynx.orchestrator.agent.dto.AgentResponse;
import com.orynx.orchestrator.agent.dto.CreateAgentRequest;
import com.orynx.orchestrator.agent.dto.UpdateAgentRequest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
public class AgentController {

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping("/api/v1/agents")
    public ResponseEntity<AgentResponse> createAgent(@RequestBody CreateAgentRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(agentService.createAgent(request));
    }

    @GetMapping("/api/v1/agents")
    public ResponseEntity<Page<AgentResponse>> listAgents(
            @RequestParam(required = false) AgentStatus status,
            Pageable pageable
    ) {
        return ResponseEntity.ok(agentService.listAgents(status, pageable));
    }

    @GetMapping("/api/v1/agents/{agentId}")
    public ResponseEntity<AgentResponse> getAgent(@PathVariable Long agentId) {
        return ResponseEntity.ok(agentService.getAgent(agentId));
    }

    @GetMapping("/api/v1/agents/by-key/{agentKey}")
    public ResponseEntity<AgentResponse> getAgentByKey(@PathVariable String agentKey) {
        return ResponseEntity.ok(agentService.getAgentByKey(agentKey));
    }

    @PatchMapping("/api/v1/agents/{agentId}")
    public ResponseEntity<AgentResponse> updateAgent(
            @PathVariable Long agentId,
            @RequestBody UpdateAgentRequest request
    ) {
        return ResponseEntity.ok(agentService.updateAgent(agentId, request));
    }

    @DeleteMapping("/api/v1/agents/{agentId}")
    public ResponseEntity<Void> deleteAgent(@PathVariable Long agentId) {
        agentService.deleteAgent(agentId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/workflows/{workflowId}/executions/{executionId}/agent-messages")
    public ResponseEntity<List<AgentMessageResponse>> listExecutionAgentMessages(
            @PathVariable Long workflowId,
            @PathVariable Long executionId
    ) {
        return ResponseEntity.ok(agentService.listExecutionAgentMessages(workflowId, executionId));
    }
}
