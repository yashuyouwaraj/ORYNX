package com.orynx.orchestrator.capability;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CapabilityResolverServiceTest {

    @Test
    void resolvesCapabilitySkillToolRuntimeDynamically() {
        CapabilityRepository capRepo = mock(CapabilityRepository.class);
        CapabilitySkillRepository skillRepo = mock(CapabilitySkillRepository.class);
        RuntimeCatalogClient rtClient = mock(RuntimeCatalogClient.class);

        when(capRepo.findByCapabilityKeyAndStatus("code.exec", CapabilityStatus.ACTIVE))
                .thenReturn(List.of(Capability.builder().capabilityKey("code.exec").status(CapabilityStatus.ACTIVE).build()));
        when(skillRepo.findByCapabilityKeyAndStatusOrderByCreatedAtDescIdDesc("code.exec", "ACTIVE"))
                .thenReturn(List.of(CapabilitySkillEntity.builder()
                        .skillKey("python.script").capabilityKey("code.exec").toolKey("python3")
                        .requiredRuntimeCapability("CODE_EXECUTION").preferredRuntimeType("PYTHON")
                        .riskLevel("HIGH").status("ACTIVE").build()));
        when(rtClient.fetchRuntimes("Bearer tok")).thenReturn(List.of(
                new RuntimeCatalogClient.RuntimeInfo("python-sandbox-3.12", "PYTHON", "3.12",
                        "AVAILABLE", true, false, Set.of("CODE_EXECUTION"), 15000, 256, true)
        ));

        CapabilityResolverService svc = new CapabilityResolverService(capRepo, skillRepo, rtClient);
        CapabilityResolverService.CapabilityResolutionResponse res = svc.resolve(
                new CapabilityResolverService.ResolveCapabilityRequest("code.exec", null, false), "Bearer tok");

        assertTrue(res.resolved());
        assertTrue(res.requiresHitl());
        assertEquals(List.of("code.exec", "python.script", "python3", "python-sandbox-3.12"), res.chain());

        // Require verified isolation when runtime is unverified -> fails closed
        CapabilityResolverService.CapabilityResolutionResponse strict = svc.resolve(
                new CapabilityResolverService.ResolveCapabilityRequest("code.exec", null, true), "Bearer tok");
        assertFalse(strict.resolved());
    }

    @Test
    void failsClosedWhenRuntimeDisabled() {
        CapabilityRepository capRepo = mock(CapabilityRepository.class);
        CapabilitySkillRepository skillRepo = mock(CapabilitySkillRepository.class);
        RuntimeCatalogClient rtClient = mock(RuntimeCatalogClient.class);

        when(capRepo.findByCapabilityKeyAndStatus("browser.nav", CapabilityStatus.ACTIVE))
                .thenReturn(List.of(Capability.builder().capabilityKey("browser.nav").status(CapabilityStatus.ACTIVE).build()));
        when(skillRepo.findByCapabilityKeyAndStatusOrderByCreatedAtDescIdDesc("browser.nav", "ACTIVE"))
                .thenReturn(List.of(CapabilitySkillEntity.builder()
                        .skillKey("playwright.nav").capabilityKey("browser.nav").toolKey("playwright")
                        .requiredRuntimeCapability("BROWSER_AUTOMATION").preferredRuntimeType("BROWSER")
                        .riskLevel("MEDIUM").status("ACTIVE").build()));
        when(rtClient.fetchRuntimes(any())).thenReturn(List.of(
                new RuntimeCatalogClient.RuntimeInfo("browser-playwright-contract", "BROWSER", "1.0-contract",
                        "CONTRACT_ONLY", false, false, Set.of("BROWSER_AUTOMATION"), 20000, 512, true)
        ));

        CapabilityResolverService svc = new CapabilityResolverService(capRepo, skillRepo, rtClient);
        CapabilityResolverService.CapabilityResolutionResponse res = svc.resolve(
                new CapabilityResolverService.ResolveCapabilityRequest("browser.nav", null, false), "Bearer tok");
        assertFalse(res.resolved());
        assertEquals("CONTRACT_ONLY", res.runtimeStatus());
    }
}
