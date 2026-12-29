package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Phase 5 REST endpoints for Advanced Agent Coordination & Dynamic AI Organizations.
 * Mounted under /api/v1/agents/missions/** to reuse existing JWT-protected gateway routing (routes[20]).
 */
@RestController
@RequestMapping("/api/v1/agents/missions")
@RequiredArgsConstructor
public class MissionCoordinationController {

    private final MissionCoordinationService coordinationService;

    @PostMapping("/{missionId}/coordination/allocate")
    public ResponseEntity<AllocationDecision> allocateTask(
            @PathVariable String missionId,
            @RequestBody AllocationTaskRequest request
    ) {
        requireUserId();
        AllocationTaskRequest scoped = new AllocationTaskRequest(
                missionId, request.taskKey(), request.preferredDepartment(),
                request.requiredCapabilities(), request.complexity(), request.riskLevel(),
                request.requiresReviewer(), request.authorAgentKey(), request.candidates()
        );
        return ResponseEntity.ok(coordinationService.allocateTask(scoped));
    }

    @PostMapping("/{missionId}/coordination/delegate")
    public ResponseEntity<DelegationRecord> delegateTask(
            @PathVariable String missionId,
            @RequestBody DelegationRequest request
    ) {
        Long userId = requireUserId();
        DelegationRequest scoped = new DelegationRequest(
                userId, missionId, request.workflowId(), request.executionId(),
                request.parentTaskKey(), request.delegatedTaskKey(),
                request.senderAgentKey(), request.recipientAgentKey(),
                request.messageType(), request.requiredCapabilities(),
                request.inputContract(), request.expectedOutputContract(),
                request.payload(), request.correlationId(),
                request.delegationDepth(), request.maxDelegationDepth(),
                request.deadlineEpochMs(), request.attemptCount(), request.maxRetries()
        );
        return ResponseEntity.ok(coordinationService.delegate(userId, scoped));
    }

    @GetMapping("/{missionId}/coordination/delegations")
    public ResponseEntity<java.util.List<DelegationRecord>> listDelegations(
            @PathVariable String missionId,
            @RequestParam Long workflowId,
            @RequestParam Long executionId,
            @RequestParam(required = false) String orgKey
    ) {
        return ResponseEntity.ok(coordinationService.listDelegations(requireUserId(), missionId, workflowId, executionId, orgKey));
    }

    @PostMapping("/{missionId}/coordination/assess")
    public ResponseEntity<CoordinatorAssessment> assessMission(
            @PathVariable String missionId,
            @RequestBody CoordinatorAssessmentRequest request
    ) {
        requireUserId();
        CoordinatorAssessmentRequest scoped = new CoordinatorAssessmentRequest(
                missionId, request.plan(), request.taskStatuses(),
                request.agentAvailability(), request.pendingApprovalTaskKeys(),
                request.activeConflictIds()
        );
        return ResponseEntity.ok(coordinationService.assessMission(scoped));
    }

    @PostMapping("/{missionId}/coordination/review")
    public ResponseEntity<PeerReviewResult> evaluatePeerReview(
            @PathVariable String missionId,
            @RequestBody PeerReviewRequest request
    ) {
        Long userId = requireUserId();
        PeerReviewRequest scoped = new PeerReviewRequest(
                missionId, request.taskKey(), request.authorAgentKey(),
                request.reviewerAgentKey(), request.taskOutput(),
                request.acceptanceCriteria(), request.attemptCount(),
                request.maxRetries(), request.fallbackAgentKey(),
                request.reviewerDisagreement()
        );
        return ResponseEntity.ok(coordinationService.evaluatePeerReview(userId, scoped));
    }

    @PostMapping("/{missionId}/coordination/context")
    public ResponseEntity<SharedContextWriteResponse> writeSharedContext(
            @PathVariable String missionId,
            @RequestBody SharedContextWriteRequest request
    ) {
        Long userId = requireUserId();
        SharedContextWriteRequest scoped = new SharedContextWriteRequest(
                missionId, request.workflowId(), request.department(),
                request.sourceAgentKey(), request.knowledgeType(),
                request.contextKey(), request.content(),
                request.evidenceRefs(), request.validatedByReviewer(),
                request.ttlSeconds()
        );
        return ResponseEntity.ok(coordinationService.writeSharedContext(userId, scoped));
    }

    @PostMapping("/{missionId}/coordination/conflicts")
    public ResponseEntity<ConflictResolutionDecision> resolveConflict(
            @PathVariable String missionId,
            @RequestBody ConflictReportRequest request
    ) {
        requireUserId();
        ConflictReportRequest scoped = new ConflictReportRequest(
                missionId, request.taskKey(), request.conflictType(),
                request.severity(), request.involvedAgentKeys(),
                request.evidenceA(), request.evidenceB(),
                request.involvesGovernanceOrAuth(), request.summary(),
                request.correlationId()
        );
        return ResponseEntity.ok(coordinationService.resolveConflict(scoped));
    }

    @PostMapping("/{missionId}/coordination/adapt")
    public ResponseEntity<AdaptiveOrgChangeResult> adaptOrganization(
            @PathVariable String missionId,
            @RequestBody AdaptiveOrgChangeRequest request
    ) {
        Long userId = requireUserId();
        return ResponseEntity.ok(coordinationService.adaptOrganization(userId, missionId, request));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
