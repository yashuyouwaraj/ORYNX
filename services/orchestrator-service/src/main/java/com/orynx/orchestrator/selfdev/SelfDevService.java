package com.orynx.orchestrator.selfdev;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Durable PostgreSQL-backed governed BUILD_ORYNX self-development workflow.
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

    private final SelfDevProposalRepository proposalRepository;
    private final boolean enabled;

    @Autowired
    public SelfDevService(
            SelfDevProposalRepository proposalRepository,
            @Value("${orynx.selfdev.enabled:false}") boolean enabled
    ) {
        this.proposalRepository = proposalRepository;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    @Transactional
    public SelfDevProposal submitProposal(Long userId, SelfDevProposalRequest req) {
        requireUser(userId);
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

        long now = System.currentTimeMillis();
        String id = "sdev-" + UUID.randomUUID().toString().substring(0, 10);
        SelfDevProposalEntity saved = proposalRepository.save(SelfDevProposalEntity.builder()
                .proposalId(id)
                .userId(userId)
                .repoScope(req.repoScope().trim())
                .taskScope(req.taskScope().trim())
                .diffSummary(req.diffSummary())
                .securityScanStatus(req.securityScanPassed() ? "PASSED" : "FAILED")
                .sandboxTestStatus(req.sandboxTestsPassed() ? "PASSED" : "FAILED")
                .status("AWAITING_HITL")
                .createdAt(now)
                .updatedAt(now)
                .build());
        return toProposal(saved);
    }

    @Transactional(readOnly = true)
    public List<SelfDevProposal> listProposals(Long userId) {
        requireUser(userId);
        return proposalRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId).stream()
                .map(SelfDevService::toProposal)
                .toList();
    }

    @Transactional(readOnly = true)
    public SelfDevProposal getProposal(Long userId, String proposalId) {
        requireUser(userId);
        SelfDevProposalEntity entity = proposalRepository.findByProposalId(proposalId)
                .orElseThrow(() -> new NoSuchElementException("Self-dev proposal not found: " + proposalId));
        if (!Objects.equals(entity.getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for self-dev proposal: " + proposalId);
        }
        return toProposal(entity);
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static SelfDevProposal toProposal(SelfDevProposalEntity e) {
        return new SelfDevProposal(
                e.getProposalId(), e.getUserId(), e.getRepoScope(), e.getTaskScope(),
                e.getDiffSummary(), e.getSecurityScanStatus(), e.getSandboxTestStatus(),
                true, e.getStatus(), e.getCreatedAt()
        );
    }
}
