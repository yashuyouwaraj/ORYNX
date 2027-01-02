package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Durable PostgreSQL-backed bounded continuous-mission controller (NO Temporal).
 * Enforces explicit maxRuns, deadline, idempotent trigger keys, pause, resume, and cancel.
 */
@Service
@RequiredArgsConstructor
public class ContinuousMissionService {

    public record ContinuousMissionState(
            String missionId,
            Long userId,
            String cronExpression,
            int maxRuns,
            int runsCompleted,
            Long deadlineAt,
            String status,
            String lastIdempotencyKey
    ) {}

    private final ContinuousMissionRepository repository;

    @Transactional
    public ContinuousMissionState create(Long userId, String missionId, String cron, int maxRuns, Long deadlineAt) {
        requireUser(userId);
        if (missionId == null || missionId.isBlank() || cron == null || cron.isBlank()) {
            throw new AgentValidationException("missionId and cronExpression are required");
        }
        String trimmedId = missionId.trim();
        Optional<ContinuousMissionEntity> existing = repository.findByMissionId(trimmedId);
        if (existing.isPresent()) {
            if (!Objects.equals(existing.get().getUserId(), userId)) {
                throw new UnauthorizedException("Access denied for continuous mission: " + trimmedId);
            }
            return toState(existing.get());
        }
        long now = System.currentTimeMillis();
        int boundedMax = Math.max(1, Math.min(maxRuns, 10_000));
        ContinuousMissionEntity saved = repository.save(ContinuousMissionEntity.builder()
                .missionId(trimmedId)
                .userId(userId)
                .cronExpression(cron.trim())
                .maxRuns(boundedMax)
                .runsCompleted(0)
                .deadlineAt(deadlineAt)
                .status("ACTIVE")
                .createdAt(now)
                .updatedAt(now)
                .build());
        return toState(saved);
    }

    @Transactional
    public ContinuousMissionState triggerTick(Long userId, String missionId, String idempotencyKey) {
        ContinuousMissionEntity cur = requireOwned(userId, missionId);
        if (!"ACTIVE".equals(cur.getStatus())) {
            throw new AgentValidationException("Cannot trigger continuous mission in state: " + cur.getStatus());
        }
        if (idempotencyKey != null && idempotencyKey.equals(cur.getLastIdempotencyKey())) {
            return toState(cur);
        }
        long now = System.currentTimeMillis();
        if (cur.getDeadlineAt() != null && now > cur.getDeadlineAt()) {
            cur.setStatus("EXPIRED");
            cur.setUpdatedAt(now);
            return toState(repository.save(cur));
        }
        int nextRuns = cur.getRunsCompleted() + 1;
        cur.setRunsCompleted(nextRuns);
        cur.setLastIdempotencyKey(idempotencyKey);
        if (nextRuns >= cur.getMaxRuns()) {
            cur.setStatus("COMPLETED");
        }
        cur.setUpdatedAt(now);
        return toState(repository.save(cur));
    }

    @Transactional
    public ContinuousMissionState transition(Long userId, String missionId, String targetStatus) {
        ContinuousMissionEntity cur = requireOwned(userId, missionId);
        if ("CANCELLED".equals(cur.getStatus()) || "COMPLETED".equals(cur.getStatus()) || "EXPIRED".equals(cur.getStatus())) {
            throw new AgentValidationException("Cannot transition terminal continuous mission: " + cur.getStatus());
        }
        cur.setStatus(targetStatus);
        cur.setUpdatedAt(System.currentTimeMillis());
        return toState(repository.save(cur));
    }

    private ContinuousMissionEntity requireOwned(Long userId, String missionId) {
        requireUser(userId);
        ContinuousMissionEntity state = repository.findByMissionId(missionId)
                .orElseThrow(() -> new NoSuchElementException("Continuous mission not found: " + missionId));
        if (!Objects.equals(state.getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for continuous mission: " + missionId);
        }
        return state;
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static ContinuousMissionState toState(ContinuousMissionEntity e) {
        return new ContinuousMissionState(
                e.getMissionId(), e.getUserId(), e.getCronExpression(), e.getMaxRuns(),
                e.getRunsCompleted(), e.getDeadlineAt(), e.getStatus(), e.getLastIdempotencyKey()
        );
    }
}
