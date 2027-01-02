package com.orynx.orchestrator.selfdev;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Governed BUILD_ORYNX self-development workflow.
 * Disabled by default (orynx.selfdev.enabled=false).
 * Blocks destructive Git commands, enforces repo scope, and requires mandatory HITL before apply/merge.
 */
@Service
public class SelfDevService {

    private static final Pattern DESTRUCTIVE_GIT = Pattern.compile(
            "(?i)(--force|force-push|reset\\s+--hard|rm\\s+-rf|push\\s+-f|clean\\s+-fdx|deploy\\s+prod)"
    );

    public record SelfDevProposalRequest(
            String repoScope,
            String taskScope,
            String diffSummary,
            boolean sandboxTestsPassed,
            boolean securityScanPassed
    ) {}

    public record SelfDevProposal(
            String proposalId,
            Long userId,
            String repoScope,
            String taskScope,
            String diffSummary,
            String securityScanStatus,
            String sandboxTestStatus,
            boolean requiresHitl,
            String status,
            long createdAt
    ) {}

    private final boolean enabled;
    private final Map<String, SelfDevProposal> proposals = new ConcurrentHashMap<>();

    public SelfDevService(@Value("${orynx.selfdev.enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public SelfDevProposal submitProposal(Long userId, SelfDevProposalRequest req) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        if (!enabled) {
            throw new AgentValidationException("BUILD_ORYNX self-development is disabled by default");
        }
        if (req == null || isBlank(req.repoScope()) || isBlank(req.taskScope()) || isBlank(req.diffSummary())) {
            throw new AgentValidationException("repoScope, taskScope, and diffSummary are required");
        }
        if (DESTRUCTIVE_GIT.matcher(req.diffSummary()).find() || DESTRUCTIVE_GIT.matcher(req.taskScope()).find()) {
            throw new SecurityException("Destructive Git or auto-deploy operation prohibited in self-dev proposal");
        }
        if (req.repoScope().contains("..")) {
            throw new SecurityException("Path traversal prohibited in repoScope");
        }

        String id = "sdev-" + UUID.randomUUID().toString().substring(0, 10);
        SelfDevProposal prop = new SelfDevProposal(
                id, userId, req.repoScope().trim(), req.taskScope().trim(), req.diffSummary(),
                req.securityScanPassed() ? "PASSED" : "FAILED",
                req.sandboxTestsPassed() ? "PASSED" : "FAILED",
                true,
                "AWAITING_HITL", // Mandatory HITL — never autonomous merge
                System.currentTimeMillis()
        );
        proposals.put(id, prop);
        return prop;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
