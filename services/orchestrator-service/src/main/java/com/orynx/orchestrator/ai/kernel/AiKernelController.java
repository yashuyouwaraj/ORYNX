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

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
