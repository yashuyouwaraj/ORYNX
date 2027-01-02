package com.orynx.orchestrator.ai.kernel;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded continuous-mission controller layered over existing scheduling semantics (NO Temporal).
 * Enforces explicit maxRuns, deadline, idempotent trigger keys, pause, resume, and cancel.
 */
@Service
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

    private final Map<String, ContinuousMissionState> store = new ConcurrentHashMap<>();

    public ContinuousMissionState create(Long userId, String missionId, String cron, int maxRuns, Long deadlineAt) {
        requireUser(userId);
        if (missionId == null || missionId.isBlank() || cron == null || cron.isBlank()) {
            throw new AgentValidationException("missionId and cronExpression are required");
        }
        int boundedMax = Math.max(1, Math.min(maxRuns, 10_000));
        ContinuousMissionState state = new ContinuousMissionState(
                missionId.trim(), userId, cron.trim(), boundedMax, 0, deadlineAt, "ACTIVE", null);
        store.put(missionId.trim(), state);
        return state;
    }

    public ContinuousMissionState triggerTick(Long userId, String missionId, String idempotencyKey) {
        ContinuousMissionState cur = requireOwned(userId, missionId);
        if (!"ACTIVE".equals(cur.status())) {
            throw new AgentValidationException("Cannot trigger continuous mission in state: " + cur.status());
        }
        if (idempotencyKey != null && idempotencyKey.equals(cur.lastIdempotencyKey())) {
            return cur; // Idempotent no-op
        }
        if (cur.deadlineAt() != null && System.currentTimeMillis() > cur.deadlineAt()) {
            ContinuousMissionState expired = new ContinuousMissionState(
                    cur.missionId(), cur.userId(), cur.cronExpression(), cur.maxRuns(),
                    cur.runsCompleted(), cur.deadlineAt(), "EXPIRED", cur.lastIdempotencyKey());
            store.put(cur.missionId(), expired);
            return expired;
        }
        int nextRuns = cur.runsCompleted() + 1;
        String nextStatus = nextRuns >= cur.maxRuns() ? "COMPLETED" : "ACTIVE";
        ContinuousMissionState updated = new ContinuousMissionState(
                cur.missionId(), cur.userId(), cur.cronExpression(), cur.maxRuns(),
                nextRuns, cur.deadlineAt(), nextStatus, idempotencyKey);
        store.put(cur.missionId(), updated);
        return updated;
    }

    public ContinuousMissionState transition(Long userId, String missionId, String targetStatus) {
        ContinuousMissionState cur = requireOwned(userId, missionId);
        if ("CANCELLED".equals(cur.status()) || "COMPLETED".equals(cur.status()) || "EXPIRED".equals(cur.status())) {
            throw new AgentValidationException("Cannot transition terminal continuous mission: " + cur.status());
        }
        ContinuousMissionState next = new ContinuousMissionState(
                cur.missionId(), cur.userId(), cur.cronExpression(), cur.maxRuns(),
                cur.runsCompleted(), cur.deadlineAt(), targetStatus, cur.lastIdempotencyKey());
        store.put(cur.missionId(), next);
        return next;
    }

    private ContinuousMissionState requireOwned(Long userId, String missionId) {
        requireUser(userId);
        ContinuousMissionState state = store.get(missionId);
        if (state == null) {
            throw new NoSuchElementException("Continuous mission not found: " + missionId);
        }
        if (!Objects.equals(state.userId(), userId)) {
            throw new UnauthorizedException("Access denied for continuous mission: " + missionId);
        }
        return state;
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }
}
