package com.orynx.orchestrator.httptrigger;

import com.orynx.orchestrator.workflow.WorkflowStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded event-driven completion waiter for synchronous HTTP triggers.
 * Supports multi-replica orchestrator deployments via Redis Pub/Sub fan-out:
 * the replica consuming Kafka workflow-completed completes any local waiter AND
 * publishes executionId:STATUS to the shared Redis channel so the replica holding
 * the waiting HTTP request wakes immediately without busy polling or DB transactions.
 */
@Component
@Slf4j
public class HttpTriggerExecutionWaiter {

    public record CompletionSignal(Long executionId, WorkflowStatus status) {}

    public static final String DEFAULT_CHANNEL = "orynx:http-trigger:completions";

    private final ConcurrentHashMap<Long, CompletableFuture<CompletionSignal>> waiters = new ConcurrentHashMap<>();
    private final AtomicInteger activeWaiters = new AtomicInteger(0);
    private final int maxGlobalWaiters;
    private final StringRedisTemplate redisTemplate;
    private final String channel;

    public HttpTriggerExecutionWaiter(int maxGlobalWaiters) {
        this(maxGlobalWaiters, null, DEFAULT_CHANNEL);
    }

    @Autowired
    public HttpTriggerExecutionWaiter(
            @Value("${orynx.http-triggers.max-global-waiters:1000}") int maxGlobalWaiters,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Value("${orynx.http-triggers.redis-fanout.channel:" + DEFAULT_CHANNEL + "}") String channel
    ) {
        this.maxGlobalWaiters = Math.max(10, maxGlobalWaiters);
        this.redisTemplate = redisTemplate;
        this.channel = (channel != null && !channel.isBlank()) ? channel.trim() : DEFAULT_CHANNEL;
    }

    public CompletableFuture<CompletionSignal> register(Long executionId) {
        if (executionId == null) {
            throw new IllegalArgumentException("executionId is required");
        }
        CompletableFuture<CompletionSignal> existing = waiters.get(executionId);
        if (existing != null) {
            return existing;
        }
        if (activeWaiters.incrementAndGet() > maxGlobalWaiters) {
            activeWaiters.decrementAndGet();
            return null;
        }
        CompletableFuture<CompletionSignal> created = new CompletableFuture<>();
        CompletableFuture<CompletionSignal> race = waiters.putIfAbsent(executionId, created);
        if (race != null) {
            activeWaiters.decrementAndGet();
            return race;
        }
        return created;
    }

    public void notifyCompleted(Long executionId, WorkflowStatus status) {
        if (executionId == null || status == null) {
            return;
        }
        completeLocal(executionId, status);
        if (redisTemplate != null) {
            try {
                redisTemplate.convertAndSend(channel, executionId + ":" + status.name());
            } catch (Exception ex) {
                log.warn("Failed to publish HTTP trigger completion for execution {} to Redis channel {}: {}",
                        executionId, channel, ex.getMessage());
            }
        }
    }

    /**
     * Invoked by RedisMessageListenerContainer when another orchestrator replica publishes
     * a completion event. Never re-publishes to avoid loops.
     */
    public void onRemoteCompletionMessage(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        int sep = message.indexOf(':');
        if (sep <= 0 || sep >= message.length() - 1) {
            return;
        }
        try {
            Long executionId = Long.parseLong(message.substring(0, sep).trim());
            WorkflowStatus status = WorkflowStatus.valueOf(message.substring(sep + 1).trim());
            completeLocal(executionId, status);
        } catch (IllegalArgumentException ignored) {
            log.debug("Ignoring malformed HTTP trigger completion payload: {}", message);
        }
    }

    private void completeLocal(Long executionId, WorkflowStatus status) {
        CompletableFuture<CompletionSignal> future = waiters.remove(executionId);
        if (future != null) {
            activeWaiters.decrementAndGet();
            future.complete(new CompletionSignal(executionId, status));
        }
    }

    public void unregister(Long executionId) {
        if (executionId == null) {
            return;
        }
        CompletableFuture<CompletionSignal> removed = waiters.remove(executionId);
        if (removed != null) {
            activeWaiters.decrementAndGet();
        }
    }

    public int getActiveWaiterCount() {
        return activeWaiters.get();
    }
}
