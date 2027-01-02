package com.orynx.orchestrator.plugin;

import com.orynx.orchestrator.capability.RuntimeCatalogClient;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PluginGovernanceIntegrationTest {

    @Test
    void assertPluginExecutableBlocksInactiveUninstalledAndUnauthorizedExternalActions() {
        PluginRepository pluginRepo = mock(PluginRepository.class);
        PluginInstallationRepository instRepo = mock(PluginInstallationRepository.class);
        PluginAuditEventRepository auditRepo = mock(PluginAuditEventRepository.class);
        RuntimeCatalogClient rtClient = mock(RuntimeCatalogClient.class);
        EnterpriseService enterprise = mock(EnterpriseService.class);

        List<PluginAuditEventEntity> audits = new ArrayList<>();
        when(auditRepo.save(any())).thenAnswer(inv -> {
            PluginAuditEventEntity a = inv.getArgument(0);
            audits.add(a);
            return a;
        });
        when(enterprise.resolveOrgForCreate(1L, "org-1")).thenReturn(100L);
        when(enterprise.resolveOrgForCreate(2L, "org-2")).thenReturn(200L);

        PluginEntity activePlugin = PluginEntity.builder()
                .id(10L).pluginKey("py-tool").version("1.0.0").orgRefId(100L)
                .displayName("Py Tool").visibility("ORG_PRIVATE").trustTier("ORG_PRIVATE")
                .requiredRuntimeType("PYTHON").permissionsJson("[\"runtime.python\"]")
                .capabilitiesJson("[\"code.exec\"]").manifestJson("{}").manifestSha256("abc")
                .status("ACTIVE").createdByUserId(1L).createdAt(1L).updatedAt(1L).build();
        when(pluginRepo.findById(10L)).thenReturn(Optional.of(activePlugin));

        PluginInstallationEntity installedNotActive = PluginInstallationEntity.builder()
                .id(1L).pluginId(10L).pluginKey("py-tool").pluginVersion("1.0.0")
                .userId(1L).orgRefId(100L).status("INSTALLED").externalActionsAuthorized(false)
                .installedAt(1L).updatedAt(1L).build();
        when(instRepo.findByPluginKeyAndUserIdAndOrgRefId("py-tool", 1L, 100L))
                .thenReturn(Optional.of(installedNotActive));
        when(instRepo.findByPluginKeyAndUserIdAndOrgRefId("py-tool", 2L, 200L))
                .thenReturn(Optional.empty());

        PluginService svc = new PluginService(pluginRepo, instRepo, auditRepo, rtClient, enterprise);

        // Uninstalled / cross-org denied
        assertThrows(UnauthorizedException.class, () -> svc.assertPluginExecutable(2L, "py-tool", "org-2", false));

        // INSTALLED (not yet ACTIVE) denied
        assertThrows(UnauthorizedException.class, () -> svc.assertPluginExecutable(1L, "py-tool", "org-1", false));

        // ACTIVE allows internal execution
        installedNotActive.setStatus("ACTIVE");
        assertEquals("py-tool", svc.assertPluginExecutable(1L, "py-tool", "org-1", false).pluginKey());

        // ACTIVE still blocks external action when externalActionsAuthorized=false
        assertThrows(UnauthorizedException.class, () -> svc.assertPluginExecutable(1L, "py-tool", "org-1", true));

        // All checks audited
        assertTrue(audits.stream().anyMatch(a -> "EXECUTE_CHECK".equals(a.getAction()) && "DENIED".equals(a.getOutcome())));
        assertTrue(audits.stream().anyMatch(a -> "EXECUTE_CHECK".equals(a.getAction()) && "SUCCESS".equals(a.getOutcome())));
    }
}
