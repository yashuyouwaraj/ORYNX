package com.orynx.orchestrator.command;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Reactive AI Command API.
 * Produces ONLY schema-validated, allowlisted UI directives (never arbitrary JavaScript).
 */
@Service
@RequiredArgsConstructor
public class CommandIntelligenceService {

    public static final Set<String> ALLOWED_ROUTES = Set.of(
            "/workspace", "/workflows", "/schedules", "/approvals", "/webhooks",
            "/forms", "/workers", "/designer", "/templates", "/integrations",
            "/capabilities", "/agents", "/memory", "/artifacts", "/marketplace",
            "/observability", "/analytics", "/intelligence"
    );

    public static final Set<String> ALLOWED_DIRECTIVE_TYPES = Set.of(
            "NAVIGATE", "OPEN_PANEL", "FOCUS_NODE", "CONFIRM_ACTION"
    );

    public record CommandRequest(String command, String missionId, String source) {}

    public record UiDirective(String type, String target, Map<String, String> params) {}

    public record CommandResponse(
            String commandId,
            String intent,
            String summary,
            boolean requiresConfirmation,
            boolean requiresHitl,
            List<UiDirective> directives,
            List<String> steps
    ) {}

    public CommandResponse interpret(Long userId, CommandRequest req) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        if (req == null || req.command() == null || req.command().isBlank()) {
            throw new AgentValidationException("command is required");
        }
        String text = req.command().trim();
        if (text.length() > 1000) {
            throw new AgentValidationException("command exceeds maximum length of 1000 characters");
        }
        String lower = text.toLowerCase(Locale.ROOT);
        boolean isVoice = "VOICE".equalsIgnoreCase(req.source());

        List<UiDirective> directives = new ArrayList<>();
        String intent;
        String summary;
        boolean requiresHitl = false;

        if (containsAny(lower, "deploy", "delete", "rollback", "payment", "purchase", "production")) {
            intent = "SENSITIVE_ACTION";
            summary = "Sensitive operation requires explicit confirmation and HITL approval.";
            requiresHitl = true;
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/approvals", Map.of())));
            directives.add(validateDirective(new UiDirective("CONFIRM_ACTION", "hitl_gate", Map.of("source", isVoice ? "voice" : "text"))));
        } else if (containsAny(lower, "world", "news", "global", "cve", "geopolit")) {
            intent = "WORLD_INTEL";
            summary = "Opening World Intelligence globe and public event feeds.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/intelligence", Map.of())));
        } else if (containsAny(lower, "failure", "latency", "observ", "trace", "kafka", "redis", "health")) {
            intent = "INFRA_QUERY";
            summary = "Opening Observability dashboard for live system diagnostics.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/observability", Map.of())));
        } else if (containsAny(lower, "memory", "graph", "knowledge")) {
            intent = "MEMORY_QUERY";
            summary = "Opening Knowledge Graph & Memory Explorer.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/memory", Map.of())));
        } else if (containsAny(lower, "artifact", "output", "file", "runtime", "sandbox")) {
            intent = "ARTIFACT_QUERY";
            summary = "Opening Artifacts & Execution Runtimes console.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/artifacts", Map.of())));
        } else if (containsAny(lower, "plugin", "marketplace", "skill", "capability")) {
            intent = "MARKETPLACE_QUERY";
            summary = "Opening Plugin Marketplace & Capability Resolution matrix.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/marketplace", Map.of())));
        } else {
            intent = "MISSION_CONTROL";
            summary = "Routing command to Workspace Mission Control.";
            directives.add(validateDirective(new UiDirective("NAVIGATE", "/workspace", Map.of())));
        }

        return new CommandResponse(
                "cmd-" + UUID.randomUUID().toString().substring(0, 8),
                intent,
                summary,
                isVoice || requiresHitl,
                requiresHitl,
                directives,
                List.of("Parsed input", "Classified intent=" + intent, "Validated UI directives")
        );
    }

    public static UiDirective validateDirective(UiDirective d) {
        if (d == null || !ALLOWED_DIRECTIVE_TYPES.contains(d.type())) {
            throw new SecurityException("Disallowed UI directive type");
        }
        if ("NAVIGATE".equals(d.type()) && !ALLOWED_ROUTES.contains(d.target())) {
            throw new SecurityException("Disallowed UI navigation route: " + d.target());
        }
        if (d.target() != null && (d.target().contains("<") || d.target().contains("javascript:"))) {
            throw new SecurityException("Unsafe UI directive target rejected");
        }
        return d;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }
}
