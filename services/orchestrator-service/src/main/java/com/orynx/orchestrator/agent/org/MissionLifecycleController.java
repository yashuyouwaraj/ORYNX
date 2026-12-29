package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Phase 4 REST endpoints for Mission Governance, Versioning & Lifecycle Control.
 * Mounted under /api/v1/agents/missions/** (reuses gateway routes[20]).
 */
@RestController
@RequestMapping("/api/v1/agents/missions")
@RequiredArgsConstructor
public class MissionLifecycleController {

    private final MissionLifecycleService lifecycleService;

    @GetMapping
    public ResponseEntity<List<MissionStateResponse>> listMissions(
            @RequestParam(required = false) String orgKey
    ) {
        return ResponseEntity.ok(lifecycleService.listMissions(requireUserId(), orgKey));
    }

    @GetMapping("/{missionId}")
    public ResponseEntity<MissionStateResponse> getMissionState(@PathVariable String missionId) {
        return ResponseEntity.ok(lifecycleService.getState(requireUserId(), missionId));
    }

    @GetMapping("/{missionId}/versions")
    public ResponseEntity<List<PlanVersionSnapshot>> listPlanVersions(@PathVariable String missionId) {
        return ResponseEntity.ok(lifecycleService.listVersions(requireUserId(), missionId));
    }

    @GetMapping("/{missionId}/versions/compare")
    public ResponseEntity<PlanDiffResult> comparePlanVersions(
            @PathVariable String missionId,
            @RequestParam int from,
            @RequestParam int to
    ) {
        return ResponseEntity.ok(lifecycleService.compareVersions(requireUserId(), missionId, from, to));
    }

    @PostMapping("/{missionId}/revise")
    public ResponseEntity<PlanVersionSnapshot> revisePlan(
            @PathVariable String missionId,
            @RequestBody RevisePlanRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.revisePlan(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/rollback")
    public ResponseEntity<PlanVersionSnapshot> rollbackPlan(
            @PathVariable String missionId,
            @RequestBody RollbackPlanRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.rollbackPlan(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/approve")
    public ResponseEntity<PlanVersionSnapshot> approvePlan(
            @PathVariable String missionId,
            @RequestBody ApprovePlanRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.approvePlan(requireUserId(), missionId, request));
    }

    @PostMapping("/{missionId}/reject")
    public ResponseEntity<MissionStateResponse> rejectPlan(
            @PathVariable String missionId,
            @RequestBody(required = false) TransitionRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.transition(
                requireUserId(), missionId, MissionLifecycleState.PLANNED, "PLAN_REJECTED",
                request != null ? request.reason() : "Plan rejected",
                request != null ? request.correlationId() : null
        ));
    }

    @PostMapping("/{missionId}/pause")
    public ResponseEntity<MissionStateResponse> pauseMission(
            @PathVariable String missionId,
            @RequestBody(required = false) TransitionRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.transition(
                requireUserId(), missionId, MissionLifecycleState.PAUSED, "MISSION_PAUSED",
                request != null ? request.reason() : "Paused by operator",
                request != null ? request.correlationId() : null
        ));
    }

    @PostMapping("/{missionId}/resume")
    public ResponseEntity<MissionStateResponse> resumeMission(
            @PathVariable String missionId,
            @RequestBody(required = false) TransitionRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.transition(
                requireUserId(), missionId, MissionLifecycleState.RUNNING, "MISSION_RESUMED",
                request != null ? request.reason() : "Resumed by operator",
                request != null ? request.correlationId() : null
        ));
    }

    @PostMapping("/{missionId}/cancel")
    public ResponseEntity<MissionStateResponse> cancelMission(
            @PathVariable String missionId,
            @RequestBody(required = false) TransitionRequest request
    ) {
        return ResponseEntity.ok(lifecycleService.transition(
                requireUserId(), missionId, MissionLifecycleState.CANCELLED, "MISSION_CANCELLED",
                request != null ? request.reason() : "Cancelled by operator",
                request != null ? request.correlationId() : null
        ));
    }

    @GetMapping("/{missionId}/audit")
    public ResponseEntity<List<MissionAuditEntry>> listMissionAudit(@PathVariable String missionId) {
        return ResponseEntity.ok(lifecycleService.listAudit(requireUserId(), missionId));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
