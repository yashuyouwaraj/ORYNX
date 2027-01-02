package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Phase 7 REST endpoints for the ORYNX AI Kernel & Model Intelligence layer.
 * Mounted under /api/v1/agents/missions/kernel/** (reuses gateway routes[20]).
 */
@RestController
@RequestMapping("/api/v1/agents/missions/kernel")
@RequiredArgsConstructor
public class AiKernelController {

    private final AiKernelService kernelService;
    private final KernelPipelineService pipelineService;
    private final AgentDebateService debateService;
    private final MissionReflectionService reflectionService;
    private final ContinuousMissionService continuousMissionService;

    @GetMapping("/models")
    public ResponseEntity<List<ModelDescriptor>> listModels() {
        requireUserId();
        return ResponseEntity.ok(kernelService.listAvailableModels());
    }

    @PostMapping("/route")
    public ResponseEntity<ModelSelectionDecision> routeModel(@RequestBody ModelSelectionRequest request) {
        requireUserId();
        return ResponseEntity.ok(kernelService.routeModel(request));
    }

    @PostMapping("/{missionId}/reason")
    public ResponseEntity<KernelDecisionResponse> reason(
            @PathVariable String missionId,
            @RequestBody KernelReasonRequest request
    ) {
        return ResponseEntity.ok(kernelService.reason(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/pipeline")
    public ResponseEntity<KernelPipelineService.KernelPipelineResponse> pipeline(
            @PathVariable String missionId,
            @RequestBody KernelReasonRequest request
    ) {
        return ResponseEntity.ok(pipelineService.executePipeline(requireUserId(), missionId, request));
    }

    @PostMapping("/debate")
    public ResponseEntity<AgentDebateService.DebateOutcome> debate(
            @RequestBody AgentDebateService.DebateRequest request
    ) {
        return ResponseEntity.ok(debateService.runBoundedDebate(requireUserId(), request));
    }

    @PostMapping("/reflect")
    public ResponseEntity<MissionReflectionService.ReflectionResult> reflect(
            @RequestBody MissionReflectionService.ReflectionRequest request
    ) {
        return ResponseEntity.ok(reflectionService.reflect(requireUserId(), request));
    }

    @PostMapping("/{missionId}/continuous")
    public ResponseEntity<ContinuousMissionService.ContinuousMissionState> createContinuous(
            @PathVariable String missionId,
            @RequestParam String cron,
            @RequestParam(defaultValue = "10") int maxRuns,
            @RequestParam(required = false) Long deadlineAt
    ) {
        return ResponseEntity.ok(continuousMissionService.create(requireUserId(), missionId, cron, maxRuns, deadlineAt));
    }

    @PostMapping("/{missionId}/continuous/cancel")
    public ResponseEntity<ContinuousMissionService.ContinuousMissionState> cancelContinuous(
            @PathVariable String missionId
    ) {
        return ResponseEntity.ok(continuousMissionService.transition(requireUserId(), missionId, "CANCELLED"));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
