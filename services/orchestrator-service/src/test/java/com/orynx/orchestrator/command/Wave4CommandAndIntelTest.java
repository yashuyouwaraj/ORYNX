package com.orynx.orchestrator.command;

import com.orynx.orchestrator.intelligence.WorldIntelligenceService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Wave4CommandAndIntelTest {

    @Test
    void commandApiValidatesDirectivesAndGatesSensitiveActions() {
        CommandIntelligenceService svc = new CommandIntelligenceService();
        var sens = svc.interpret(1L, new CommandIntelligenceService.CommandRequest("deploy production build", null, "VOICE"));
        assertTrue(sens.requiresHitl());
        assertTrue(sens.requiresConfirmation());
        assertEquals("/approvals", sens.directives().get(0).target());

        var world = svc.interpret(1L, new CommandIntelligenceService.CommandRequest("show world news", null, "TEXT"));
        assertEquals("/intelligence", world.directives().get(0).target());

        // Reject arbitrary JS or unallowlisted routes
        assertThrows(SecurityException.class, () -> CommandIntelligenceService.validateDirective(
                new CommandIntelligenceService.UiDirective("EVAL_JS", "alert(1)", Map.of())));
        assertThrows(SecurityException.class, () -> CommandIntelligenceService.validateDirective(
                new CommandIntelligenceService.UiDirective("NAVIGATE", "javascript:alert(1)", Map.of())));
        assertThrows(SecurityException.class, () -> CommandIntelligenceService.validateDirective(
                new CommandIntelligenceService.UiDirective("NAVIGATE", "/admin/secret", Map.of())));
    }

    @Test
    void worldIntelligenceDegradesGracefullyWhenLiveFetchDisabledAndCaches() {
        WorldIntelligenceService svc = new WorldIntelligenceService(false);
        var first = svc.getWorldIntelligence();
        assertFalse(first.cached());
        assertFalse(first.events().isEmpty());
        var second = svc.getWorldIntelligence();
        assertTrue(second.cached());
    }
}
