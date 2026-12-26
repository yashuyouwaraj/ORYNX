package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EnterpriseControllerTest {

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void rejectsUnauthenticatedRequestsAcrossAllEndpoints() {
        EnterpriseService svc = mock(EnterpriseService.class);
        EnterpriseController ctrl = new EnterpriseController(svc);

        UserContext.clear();
        assertThrows(UnauthorizedException.class, () -> ctrl.createOrg(new CreateOrgRequest("a", "A", "c1")));
        assertThrows(UnauthorizedException.class, () -> ctrl.getOrg("a"));
        assertThrows(UnauthorizedException.class, () -> ctrl.suspendOrg("a", "c1"));
        assertThrows(UnauthorizedException.class, () -> ctrl.reactivateOrg("a", "c1"));
        assertThrows(UnauthorizedException.class, () -> ctrl.createWorkspace("a", new CreateWorkspaceRequest("w", "W", "c1")));
        assertThrows(UnauthorizedException.class, () -> ctrl.assignMember("a", new AssignMemberRequest(2L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "c1")));
        assertThrows(UnauthorizedException.class, () -> ctrl.updatePolicy("a", new UpdatePolicyRequest(List.of("nvidia"), List.of(), 8192, 1000L, true, true, "c1")));
        assertThrows(UnauthorizedException.class, () -> ctrl.checkModelPolicy("a", new ModelPolicyCheckRequest("nvidia", "m", 1024, 0L)));
        assertThrows(UnauthorizedException.class, () -> ctrl.recordUsage("a", new RecordUsageRequest("k", "w", "MODEL", "nvidia", "m", 10, 5, 0.0, false)));
        assertThrows(UnauthorizedException.class, () -> ctrl.getUsageSummary("a"));
        assertThrows(UnauthorizedException.class, () -> ctrl.listAudit("a"));

        verifyNoInteractions(svc);
    }

    @Test
    void verifiesAllTwelveRolePermissionBoundariesAndDeniesEscalation() {
        for (EnterpriseRole role : EnterpriseRole.values()) {
            Set<EnterprisePermission> perms = EnterpriseService.permissionsFor(role);
            assertTrue(perms.contains(EnterprisePermission.VIEW_ORG), "Every role must have VIEW_ORG: " + role);
        }
        assertFalse(EnterpriseService.permissionsFor(EnterpriseRole.VIEWER).contains(EnterprisePermission.MANAGE_WORKSPACES));
        assertFalse(EnterpriseService.permissionsFor(EnterpriseRole.BILLING_ADMIN).contains(EnterprisePermission.MANAGE_POLICIES));
        assertFalse(EnterpriseService.permissionsFor(EnterpriseRole.BILLING_ADMIN).contains(EnterprisePermission.MANAGE_CONNECTORS));
        assertFalse(EnterpriseService.permissionsFor(EnterpriseRole.MEMBER).contains(EnterprisePermission.APPROVE_ACTIONS));
        assertFalse(EnterpriseService.permissionsFor(EnterpriseRole.AUDITOR).contains(EnterprisePermission.MANAGE_MEMBERS));
        assertTrue(EnterpriseService.permissionsFor(EnterpriseRole.APPROVER).contains(EnterprisePermission.APPROVE_ACTIONS));
        assertTrue(EnterpriseService.permissionsFor(EnterpriseRole.SECURITY_ADMIN).contains(EnterprisePermission.MANAGE_POLICIES));
        assertTrue(EnterpriseService.permissionsFor(EnterpriseRole.ORGANIZATION_OWNER).contains(EnterprisePermission.MANAGE_ORG));
        assertTrue(EnterpriseService.permissionsFor(EnterpriseRole.PLATFORM_ADMIN).contains(EnterprisePermission.MANAGE_ORG));
    }

    @Test
    void passesAuthenticatedUserContextToServiceWithoutTrustingClientIdentity() {
        EnterpriseService svc = mock(EnterpriseService.class);
        EnterpriseController ctrl = new EnterpriseController(svc);
        UserContext.set(42L, "owner@acme.test");

        when(svc.getOrganization(42L, "acme")).thenReturn(
                new OrgResponse("acme", "Acme", 42L, OrgStatus.ACTIVE, 100L)
        );
        ResponseEntity<OrgResponse> res = ctrl.getOrg("acme");
        assertEquals(200, res.getStatusCode().value());
        assertEquals("acme", res.getBody().orgKey());
        verify(svc).getOrganization(42L, "acme");
    }
}
