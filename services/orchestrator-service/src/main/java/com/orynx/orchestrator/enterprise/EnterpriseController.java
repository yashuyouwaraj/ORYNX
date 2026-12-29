package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Phase 8 Enterprise Platform REST APIs.
 * Mounted under /api/v1/agents/enterprise/** (reuses gateway routes[20]).
 */
@RestController
@RequestMapping("/api/v1/agents/enterprise")
@RequiredArgsConstructor
public class EnterpriseController {

    private final EnterpriseService enterpriseService;

    @PostMapping("/orgs")
    public ResponseEntity<OrgResponse> createOrg(@RequestBody CreateOrgRequest request) {
        return ResponseEntity.ok(enterpriseService.createOrganization(requireUserId(), request));
    }

    @GetMapping("/orgs/mine")
    public ResponseEntity<List<MyOrgResponse>> listMyOrgs() {
        return ResponseEntity.ok(enterpriseService.listMyOrganizations(requireUserId()));
    }

    @GetMapping("/orgs/{orgKey}")
    public ResponseEntity<OrgResponse> getOrg(@PathVariable String orgKey) {
        return ResponseEntity.ok(enterpriseService.getOrganization(requireUserId(), orgKey));
    }

    @PostMapping("/orgs/{orgKey}/suspend")
    public ResponseEntity<OrgResponse> suspendOrg(
            @PathVariable String orgKey,
            @RequestParam(required = false) String correlationId
    ) {
        return ResponseEntity.ok(enterpriseService.setOrganizationStatus(requireUserId(), orgKey, OrgStatus.SUSPENDED, correlationId));
    }

    @PostMapping("/orgs/{orgKey}/reactivate")
    public ResponseEntity<OrgResponse> reactivateOrg(
            @PathVariable String orgKey,
            @RequestParam(required = false) String correlationId
    ) {
        return ResponseEntity.ok(enterpriseService.setOrganizationStatus(requireUserId(), orgKey, OrgStatus.ACTIVE, correlationId));
    }

    @PostMapping("/orgs/{orgKey}/workspaces")
    public ResponseEntity<WorkspaceResponse> createWorkspace(
            @PathVariable String orgKey,
            @RequestBody CreateWorkspaceRequest request
    ) {
        return ResponseEntity.ok(enterpriseService.createWorkspace(requireUserId(), orgKey, request));
    }

    @GetMapping("/orgs/{orgKey}/workspaces")
    public ResponseEntity<List<WorkspaceResponse>> listWorkspaces(@PathVariable String orgKey) {
        return ResponseEntity.ok(enterpriseService.listWorkspaces(requireUserId(), orgKey));
    }

    @PostMapping("/orgs/{orgKey}/members")
    public ResponseEntity<MemberResponse> assignMember(
            @PathVariable String orgKey,
            @RequestBody AssignMemberRequest request
    ) {
        return ResponseEntity.ok(enterpriseService.assignMember(requireUserId(), orgKey, request));
    }

    @PutMapping("/orgs/{orgKey}/policy")
    public ResponseEntity<PolicyResponse> updatePolicy(
            @PathVariable String orgKey,
            @RequestBody UpdatePolicyRequest request
    ) {
        return ResponseEntity.ok(enterpriseService.updatePolicy(requireUserId(), orgKey, request));
    }

    @PostMapping("/orgs/{orgKey}/policy/check-model")
    public ResponseEntity<ModelPolicyCheckResponse> checkModelPolicy(
            @PathVariable String orgKey,
            @RequestBody ModelPolicyCheckRequest request
    ) {
        return ResponseEntity.ok(enterpriseService.evaluateModelPolicy(requireUserId(), orgKey, request));
    }

    @PostMapping("/orgs/{orgKey}/policy/check-http")
    public ResponseEntity<HttpPolicyCheckResponse> checkHttpPolicy(
            @PathVariable String orgKey,
            @RequestBody HttpPolicyCheckRequest request
    ) {
        return ResponseEntity.ok(enterpriseService.evaluateHttpPolicy(requireUserId(), orgKey, request));
    }

    @PostMapping("/orgs/{orgKey}/usage")
    public ResponseEntity<Map<String, Boolean>> recordUsage(
            @PathVariable String orgKey,
            @RequestBody RecordUsageRequest request
    ) {
        boolean recorded = enterpriseService.recordUsage(requireUserId(), orgKey, request);
        return ResponseEntity.ok(Map.of("recorded", recorded));
    }

    @GetMapping("/orgs/{orgKey}/usage/summary")
    public ResponseEntity<UsageSummaryResponse> getUsageSummary(@PathVariable String orgKey) {
        return ResponseEntity.ok(enterpriseService.getUsageSummary(requireUserId(), orgKey));
    }

    @GetMapping("/orgs/{orgKey}/audit")
    public ResponseEntity<List<EnterpriseAuditResponse>> listAudit(@PathVariable String orgKey) {
        return ResponseEntity.ok(enterpriseService.listAuditEvents(requireUserId(), orgKey));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
