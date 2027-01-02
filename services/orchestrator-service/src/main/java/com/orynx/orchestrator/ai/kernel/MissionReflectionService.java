package com.orynx.orchestrator.ai.kernel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Durable PostgreSQL-backed evidence-backed mission reflection & policy-controlled agent trust scoring.
 * Never allows an agent to grant itself additional permissions or bypass governance.
 */
@Service
@RequiredArgsConstructor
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

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MissionReflectionRepository reflectionRepository;
    private final AgentEvolutionMetricRepository evolutionRepository;

    @Transactional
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

        String agentKey = (req.agentKey() != null && !req.agentKey().isBlank()) ? req.agentKey().trim() : "default";
        long now = System.currentTimeMillis();

        AgentEvolutionMetricEntity metric = evolutionRepository.findByUserIdAndAgentKey(userId, agentKey)
                .orElseGet(() -> AgentEvolutionMetricEntity.builder()
                        .userId(userId)
                        .agentKey(agentKey)
                        .totalTasks(0)
                        .succeededTasks(0)
                        .failedTasks(0)
                        .trustScore(0.50)
                        .privilegeEscalationBlocked(true)
                        .updatedAt(now)
                        .build());

        double delta = succeeded ? 0.04 : -0.06;
        double updatedTrust = Math.max(0.0, Math.min(1.0, Math.round((metric.getTrustScore() + delta) * 100.0) / 100.0));
        metric.setTotalTasks(metric.getTotalTasks() + 1);
        if (succeeded) {
            metric.setSucceededTasks(metric.getSucceededTasks() + 1);
        } else {
            metric.setFailedTasks(metric.getFailedTasks() + 1);
        }
        metric.setTrustScore(updatedTrust);
        metric.setPrivilegeEscalationBlocked(true);
        metric.setUpdatedAt(now);
        evolutionRepository.save(metric);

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

        String reflectionId = "ref-" + UUID.randomUUID().toString().substring(0, 8);
        reflectionRepository.save(MissionReflectionEntity.builder()
                .reflectionId(reflectionId)
                .userId(userId)
                .missionId(req.missionId().trim())
                .outcome(outcome)
                .qualityScore(quality)
                .failureCategory(req.failureCategory())
                .summary(String.join("; ", lessons))
                .lessonsJson(toJson(lessons))
                .proposalsJson(toJson(proposals))
                .evidenceRefsJson(toJson(evidence))
                .createdAt(now)
                .build());

        return new ReflectionResult(
                reflectionId,
                req.missionId(),
                outcome,
                quality,
                updatedTrust,
                req.requestedPermissionEscalation(),
                lessons,
                proposals
        );
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception ex) {
            return "[]";
        }
    }
}
