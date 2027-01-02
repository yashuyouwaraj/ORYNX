package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evidence-backed mission reflection & policy-controlled agent trust scoring.
 * Never allows an agent to grant itself additional permissions or bypass governance.
 */
@Service
public class MissionReflectionService {

    public record ReflectionRequest(
            String missionId,
            String agentKey,
            String outcome,
            String failureCategory,
            List<String> evidenceRefs,
            boolean requestedPermissionEscalation
    ) {}

    public record ReflectionResult(
            String reflectionId,
            String missionId,
            String outcome,
            double qualityScore,
            double updatedTrustScore,
            boolean escalationDenied,
            List<String> lessons,
            List<String> improvementProposals
    ) {}

    private final Map<String, Double> trustScores = new ConcurrentHashMap<>();

    public ReflectionResult reflect(Long userId, ReflectionRequest req) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        if (req == null || req.missionId() == null || req.missionId().isBlank()) {
            throw new AgentValidationException("missionId is required");
        }
        String outcome = req.outcome() != null ? req.outcome().trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
        List<String> evidence = req.evidenceRefs() != null ? req.evidenceRefs() : List.of();
        boolean succeeded = "COMPLETED".equals(outcome) || "SUCCESS".equals(outcome);
        double quality = succeeded ? (evidence.isEmpty() ? 0.70 : 0.90) : 0.35;

        String key = userId + ":" + (req.agentKey() != null ? req.agentKey().trim() : "default");
        double prev = trustScores.getOrDefault(key, 0.50);
        double delta = succeeded ? 0.04 : -0.06;
        // Trust score strictly bounded [0.0, 1.0]; never grants permissions automatically.
        double updated = Math.max(0.0, Math.min(1.0, Math.round((prev + delta) * 100.0) / 100.0));
        trustScores.put(key, updated);

        List<String> lessons = new ArrayList<>();
        List<String> proposals = new ArrayList<>();
        if (succeeded) {
            lessons.add("Mission completed with evidence count=" + evidence.size());
        } else {
            lessons.add("Failure classified as " + (req.failureCategory() != null ? req.failureCategory() : "UNCLASSIFIED"));
            proposals.add("Tighten pre-execution validation and retry policy before re-running");
        }
        if (req.requestedPermissionEscalation()) {
            proposals.add("DENIED: Autonomous permission escalation is prohibited; submit explicit admin/HITL request");
        }

        return new ReflectionResult(
                "ref-" + UUID.randomUUID().toString().substring(0, 8),
                req.missionId(),
                outcome,
                quality,
                updated,
                req.requestedPermissionEscalation(),
                lessons,
                proposals
        );
    }
}
