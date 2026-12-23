package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * REST endpoints for Dynamic Multi-Agent Organization Engine.
 * Mounted under /api/v1/agents/missions/** to reuse existing JWT-protected
 * gateway routing (routes[20]: /api/v1/agents/**).
 */
@RestController
@RequestMapping("/api/v1/agents/missions")
@RequiredArgsConstructor
public class MissionOrganizationController {

    private final MissionOrganizationService missionOrganizationService;

    @PostMapping("/plan")
    public ResponseEntity<MissionOrganizationPlan> planMissionOrganization(
            @RequestBody PlanMissionRequest request
    ) {
        requireUserId();
        return ResponseEntity.ok(missionOrganizationService.planOrganization(request));
    }

    @PostMapping("/provision")
    public ResponseEntity<ProvisionMissionOrgResponse> provisionMissionOrganization(
            @RequestBody ProvisionMissionOrgRequest request
    ) {
        Long userId = requireUserId();
        return ResponseEntity.ok(missionOrganizationService.provisionOrganization(userId, request));
    }

    @PostMapping("/materialize")
    public ResponseEntity<MaterializeMissionResponse> materializeMissionWorkflow(
            @RequestBody ProvisionMissionOrgRequest request
    ) {
        Long userId = requireUserId();
        return ResponseEntity.ok(missionOrganizationService.materializeWorkflow(userId, request));
    }

    @PostMapping("/validate-output")
    public ResponseEntity<ValidateAgentOutputResponse> validateAgentOutput(
            @RequestBody ValidateAgentOutputRequest request
    ) {
        requireUserId();
        return ResponseEntity.ok(missionOrganizationService.validateAgentOutput(request));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
