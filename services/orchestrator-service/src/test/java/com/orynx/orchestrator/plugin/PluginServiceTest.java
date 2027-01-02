package com.orynx.orchestrator.plugin;

import com.orynx.orchestrator.capability.CapabilityConflictException;
import com.orynx.orchestrator.capability.CapabilityValidationException;
import com.orynx.orchestrator.capability.RuntimeCatalogClient;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PluginServiceTest {

    @Test
    void manifestValidatorRejectsInvalidForbiddenAndUntrustedPermissions() {
        assertThrows(CapabilityValidationException.class, () -> PluginManifestValidator.validateKey("BAD KEY!"));
        assertThrows(CapabilityValidationException.class, () -> PluginManifestValidator.validateVersion("v1"));
        assertThrows(CapabilityValidationException.class, () ->
                PluginManifestValidator.validatePermissions(List.of("docker.socket"), "VERIFIED"));
        assertThrows(CapabilityValidationException.class, () ->
                PluginManifestValidator.validatePermissions(List.of("backend.direct"), "VERIFIED"));
        assertThrows(CapabilityValidationException.class, () ->
                PluginManifestValidator.validatePermissions(List.of("runtime.browser"), "UNTRUSTED"));
        assertEquals(List.of("artifact.read"),
                PluginManifestValidator.validatePermissions(List.of("artifact.read"), "UNTRUSTED"));
    }

    @Test
    void pluginLifecycleEnforcesVersionConflictCrossOrgIsolationNoSilentAuthAndAuditing() {
        PluginRepository pluginRepo = mock(PluginRepository.class);
        PluginInstallationRepository instRepo = mock(PluginInstallationRepository.class);
        PluginAuditEventRepository auditRepo = mock(PluginAuditEventRepository.class);
        RuntimeCatalogClient rtClient = mock(RuntimeCatalogClient.class);
        EnterpriseService enterprise = mock(EnterpriseService.class);

        Map<String, PluginEntity> plugins = new HashMap<>();
        List<PluginAuditEventEntity> audits = new ArrayList<>();
        Map<String, PluginInstallationEntity> installs = new HashMap<>();

        when(pluginRepo.existsByPluginKeyAndVersion(anyString(), anyString())).thenAnswer(inv ->
                plugins.containsKey(inv.getArgument(0) + "@" + inv.getArgument(1)));
        when(pluginRepo.save(any(PluginEntity.class))).thenAnswer(inv -> {
            PluginEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId((long) plugins.size() + 1);
            plugins.put(e.getPluginKey() + "@" + e.getVersion(), e);
            return e;
        });
        when(pluginRepo.findById(anyLong())).thenAnswer(inv ->
                plugins.values().stream().filter(p -> Objects.equals(p.getId(), inv.getArgument(0))).findFirst());
        when(pluginRepo.findByPluginKeyAndVersion(anyString(), anyString())).thenAnswer(inv ->
                Optional.ofNullable(plugins.get(inv.getArgument(0) + "@" + inv.getArgument(1))));
        when(pluginRepo.findByPluginKeyOrderByCreatedAtDescIdDesc(anyString())).thenAnswer(inv ->
                plugins.values().stream().filter(p -> p.getPluginKey().equals(inv.getArgument(0))).toList());
        when(auditRepo.save(any(PluginAuditEventEntity.class))).thenAnswer(inv -> {
            PluginAuditEventEntity a = inv.getArgument(0);
            audits.add(a);
            return a;
        });
        when(instRepo.findByPluginKeyAndUserIdAndOrgRefId(anyString(), anyLong(), any())).thenAnswer(inv ->
                Optional.ofNullable(installs.get(inv.getArgument(0) + ":" + inv.getArgument(1) + ":" + inv.getArgument(2))));
        when(instRepo.save(any(PluginInstallationEntity.class))).thenAnswer(inv -> {
            PluginInstallationEntity i = inv.getArgument(0);
            installs.put(i.getPluginKey() + ":" + i.getUserId() + ":" + i.getOrgRefId(), i);
            return i;
        });

        when(enterprise.resolveOrgForCreate(1L, "org-1")).thenReturn(100L);
        when(enterprise.resolveOrgForCreate(2L, "org-2")).thenReturn(200L);
        doThrow(new UnauthorizedException("cross-org denied")).when(enterprise).verifyOrgAccess(2L, 100L, false);
        when(rtClient.fetchRuntimes(any())).thenReturn(List.of(
                new RuntimeCatalogClient.RuntimeInfo("python-sandbox-3.12", "PYTHON", "3.12",
                        "AVAILABLE", true, false, Set.of("CODE_EXECUTION"), 15000, 256, true)
        ));

        PluginService svc = new PluginService(pluginRepo, instRepo, auditRepo, rtClient, enterprise);

        PluginDtos.RegisterPluginRequest req = new PluginDtos.RegisterPluginRequest(
                "data-helper", "1.0.0", "org-1", "Data Helper", "Parses JSON",
                "ORG_PRIVATE", "ORG_PRIVATE", "PYTHON",
                List.of("artifact.read"), List.of("data.parse"), null
        );
        PluginDtos.PluginResponse created = svc.registerPlugin(1L, req);
        assertEquals("data-helper", created.pluginKey());

        // Version conflict
        assertThrows(CapabilityConflictException.class, () -> svc.registerPlugin(1L, req));

        // Cross-org private install denied
        assertThrows(UnauthorizedException.class, () -> svc.installPlugin(
                2L, "data-helper", new PluginDtos.InstallPluginRequest("1.0.0", "org-2", null), "Bearer t"));

        // Owner install succeeds, externalActionsAuthorized MUST be false
        PluginDtos.PluginResponse installed = svc.installPlugin(
                1L, "data-helper", new PluginDtos.InstallPluginRequest("1.0.0", "org-1", null), "Bearer t");
        assertEquals("INSTALLED", installed.installationStatus());
        assertFalse(installed.externalActionsAuthorized());

        // Activate audited
        PluginDtos.PluginResponse active = svc.setInstallationStatus(1L, "data-helper", "org-1", "ACTIVE");
        assertEquals("ACTIVE", active.installationStatus());
        assertTrue(audits.size() >= 3);
    }
}
