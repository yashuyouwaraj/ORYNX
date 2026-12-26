package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Phase 6 REST endpoints for Autonomous Mission Intelligence & Adaptive Planning.
 * Mounted under /api/v1/agents/missions/** to reuse existing JWT-protected gateway routing (routes[20]).
 */
@RestController
@RequestMapping("/api/v1/agents/missions")
@RequiredArgsConstructor
public class MissionIntelligenceController {

    private final MissionIntelligenceService intelligenceService;

    @PostMapping("/{missionId}/intelligence/assess")
    public ResponseEntity<MissionIntelligenceAssessResponse> assessMission(
            @PathVariable String missionId,
            @RequestBody(required = false) MissionIntelligenceAssessRequest request
    ) {
        return ResponseEntity.ok(intelligenceService.assess(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/intelligence/propose-plan")
    public ResponseEntity<ProposedAdaptivePlanResponse> proposeAdaptivePlan(
            @PathVariable String missionId,
            @RequestBody ProposeAdaptivePlanRequest request
    ) {
        return ResponseEntity.ok(intelligenceService.proposeAdaptivePlan(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/intelligence/apply-revision")
    public ResponseEntity<ApplyAdaptiveRevisionResponse> applyApprovedRevision(
            @PathVariable String missionId,
            @RequestBody ApplyAdaptiveRevisionRequest request
    ) {
        return ResponseEntity.ok(intelligenceService.applyApprovedRevision(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/intelligence/learning")
    public ResponseEntity<RecordMissionLearningResponse> recordLearning(
            @PathVariable String missionId,
            @RequestBody RecordMissionLearningRequest request
    ) {
        return ResponseEntity.ok(intelligenceService.recordLearning(requireUserId(), missionId, request));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
