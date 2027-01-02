package com.orynx.execution.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded operational metrics for execution-service worker pools, execution attempts,
 * retries, and fencing/recovery events.
 * Strictly avoids unbounded labels (never workflowId, executionId, traceId, or workerId).
 */
@Component
public class ExecutionMetrics {

    private final Counter attemptsSucceeded;
    private final Counter attemptsFailed;
    private final Counter taskRetries;
    private final Counter workerFenced;
    private final Counter workerRejected;
    private final Counter dagRecoveries;
    private final Counter dagTimeouts;
    private final Counter httpSsrfBlocked;
    private final Timer executionSuccessDuration;
    private final Timer executionFailureDuration;
    private final Timer checkpointDuration;
    private final MeterRegistry registry;
    private static final Set<String> KNOWN_TASK_TYPES = Set.of(
            "NOOP", "ECHO", "TRANSFORM", "SIMULATED", "HTTP_CALL", "HUMAN_WAIT"
    );
    private static final Set<String> KNOWN_DAG_OUTCOMES = Set.of(
            "COMPLETED", "FAILED", "SKIPPED", "TIMED_OUT", "CANCELLED", "WAITING_HUMAN", "UNKNOWN"
    );
    private static final Set<String> KNOWN_RETRY_OUTCOMES = Set.of(
            "SUCCEEDED_AFTER_RETRY",
            "EXHAUSTED",
            "CANCELLED_DURING_BACKOFF",
            "FENCED_DURING_BACKOFF",
            "PAUSED_DURING_BACKOFF",
            "SHUTDOWN_DURING_BACKOFF",
            "UNKNOWN"
    );
    private static final Set<String> KNOWN_KAFKA_TOPICS = Set.of(
            "workflow-execution",
            "workflow-cancelled",
            "workflow-paused",
            "workflow-resumed",
            "task-started",
            "task-completed",
            "workflow-completed",
            "workflow-execution-paused"
    );

    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final AtomicInteger queuedExecutions = new AtomicInteger(0);
    private final AtomicInteger activeDagTasks = new AtomicInteger(0);
    private final ConcurrentHashMap<String, AtomicInteger> assignedPartitionsByTopic = new ConcurrentHashMap<>();

    public ExecutionMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.attemptsSucceeded = Counter.builder("orynx.execution.attempts")
                .tag("outcome", "SUCCESS")
                .description("Total task execution attempts completed successfully")
                .register(registry);
        this.attemptsFailed = Counter.builder("orynx.execution.attempts")
                .tag("outcome", "FAILED")
                .description("Total task execution attempts that failed")
                .register(registry);
        this.taskRetries = Counter.builder("orynx.execution.retries")
                .description("Total task retry attempts executed by execution-service")
                .register(registry);
        this.workerFenced = Counter.builder("orynx.execution.fenced")
                .description("Total workflow executions aborted due to stale worker fencing")
                .register(registry);
        this.workerRejected = Counter.builder("orynx.worker.pool.rejected")
                .description("Total workflow dispatches rejected due to worker pool saturation")
                .register(registry);
        this.dagRecoveries = Counter.builder("orynx.dag.recoveries")
                .description("Total DAG workflow executions resumed from durable task checkpoints")
                .register(registry);
        this.dagTimeouts = Counter.builder("orynx.dag.task.timeouts")
                .description("Total DAG task attempts terminated due to timeout")
                .register(registry);
        this.httpSsrfBlocked = Counter.builder("orynx.dag.http.ssrf.blocked")
                .description("Total outbound HTTP_CALL attempts blocked by SSRF or egress policy")
                .register(registry);
        this.checkpointDuration = Timer.builder("orynx.dag.checkpoint.duration")
                .description("Duration of durable task checkpoint persistence operations")
                .register(registry);

        this.executionSuccessDuration = Timer.builder("orynx.execution.duration")
                .tag("outcome", "COMPLETED")
                .description("Duration of workflow executions on execution-service workers")
                .publishPercentileHistogram(true)
                .serviceLevelObjectives(
                        Duration.ofMillis(100),
                        Duration.ofMillis(500),
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(120)
                )
                .register(registry);

        this.executionFailureDuration = Timer.builder("orynx.execution.duration")
                .tag("outcome", "FAILED")
                .description("Duration of failed workflow executions on execution-service workers")
                .publishPercentileHistogram(true)
                .serviceLevelObjectives(
                        Duration.ofMillis(100),
                        Duration.ofMillis(500),
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(15),
                        Duration.ofSeconds(30),
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(120)
                )
                .register(registry);

        Gauge.builder("orynx.worker.pool.active", activeWorkers, AtomicInteger::get)
                .description("Currently active worker threads executing workflows")
                .register(registry);
        Gauge.builder("orynx.worker.pool.queue.size", queuedExecutions, AtomicInteger::get)
                .description("Current worker pool queue depth")
                .register(registry);
        Gauge.builder("orynx.dag.active.tasks", activeDagTasks, AtomicInteger::get)
                .description("Currently active parallel DAG task executions")
                .register(registry);
    }

    public void recordDagTaskOutcome(String taskType, String outcome, long durationMs) {
        String safeType = normalizeTaskTypeTag(taskType);
        String safeOutcome = normalizeDagOutcomeTag(outcome);
        Counter.builder("orynx.dag.tasks")
                .tag("task_type", safeType)
                .tag("outcome", safeOutcome)
                .description("Total DAG task completions by handler type and bounded outcome")
                .register(registry)
                .increment();
        Timer.builder("orynx.dag.task.duration")
                .tag("task_type", safeType)
                .tag("outcome", safeOutcome)
                .description("Duration of DAG task executions by handler type and bounded outcome")
                .register(registry)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    public void recordDagTaskTimeout() {
        dagTimeouts.increment();
    }

    public void recordHttpRequest(String method, String statusClass) {
        String safeMethod = normalizeHttpMethodTag(method);
        String safeClass = (statusClass == null || statusClass.isBlank()) ? "ERROR" : statusClass;
        Counter.builder("orynx.dag.http.requests")
                .tag("method", safeMethod)
                .tag("status_class", safeClass)
                .description("Total outbound HTTP_CALL task requests by method and bounded status class")
                .register(registry)
                .increment();
    }

    public void recordHttpSsrfBlocked() {
        httpSsrfBlocked.increment();
    }

    public void recordHttpDuration(String method, String outcome, long durationMs) {
        String safeMethod = normalizeHttpMethodTag(method);
        String safeOutcome = normalizeHttpOutcomeTag(outcome);
        Timer.builder("orynx.dag.http.duration")
                .tag("method", safeMethod)
                .tag("outcome", safeOutcome)
                .description("Duration of outbound HTTP_CALL executions by method and bounded outcome")
                .publishPercentileHistogram(true)
                .register(registry)
                .record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
    }

    public void recordHttpOutcome(String method, String outcome) {
        String safeMethod = normalizeHttpMethodTag(method);
        String safeOutcome = normalizeHttpOutcomeTag(outcome);
        Counter.builder("orynx.dag.http.outcomes")
                .tag("method", safeMethod)
                .tag("outcome", safeOutcome)
                .description("Outbound HTTP_CALL requests by method and explicit outcome classification")
                .register(registry)
                .increment();
        if ("OUTCOME_UNKNOWN".equals(safeOutcome)) {
            Counter.builder("orynx.dag.http.outcome_unknown")
                    .tag("method", safeMethod)
                    .description("Outbound HTTP_CALL requests with ambiguous post-dispatch outcome")
                    .register(registry)
                    .increment();
        }
    }

    public void recordHttpError(String method, String errorCategory) {
        String safeMethod = normalizeHttpMethodTag(method);
        String safeCategory = normalizeHttpErrorCategoryTag(errorCategory);
        Counter.builder("orynx.dag.http.errors")
                .tag("method", safeMethod)
                .tag("error_category", safeCategory)
                .description("Outbound HTTP_CALL errors by method and bounded error category")
                .register(registry)
                .increment();
    }

    public void recordHttpBulkheadRejected(String reason) {
        String safeReason = switch (reason == null ? "" : reason.trim().toUpperCase(Locale.ROOT)) {
            case "GLOBAL_POOL", "HOST_LIMIT", "ACQUIRE_TIMEOUT", "REGISTRY_FULL", "INTERRUPTED" ->
                    reason.trim().toUpperCase(Locale.ROOT);
            default -> "OTHER";
        };
        Counter.builder("orynx.dag.http.bulkhead.rejected")
                .tag("reason", safeReason)
                .description("Outbound HTTP_CALL requests rejected by global or per-host bulkheads")
                .register(registry)
                .increment();
    }

    public void recordHttpCircuitBreakerRejected(String state) {
        String safeState = switch (state == null ? "" : state.trim().toUpperCase(Locale.ROOT)) {
            case "OPEN", "HALF_OPEN_LIMIT", "REGISTRY_FULL" -> state.trim().toUpperCase(Locale.ROOT);
            default -> "OTHER";
        };
        Counter.builder("orynx.dag.http.circuit_breaker.rejected")
                .tag("state", safeState)
                .description("Outbound HTTP_CALL requests rejected by per-host circuit breakers")
                .register(registry)
                .increment();
    }

    public void recordHttpRetry(String method, String outcome) {
        String safeMethod = normalizeHttpMethodTag(method);
        String safeOutcome = normalizeHttpOutcomeTag(outcome);
        Counter.builder("orynx.dag.http.retries")
                .tag("method", safeMethod)
                .tag("outcome", safeOutcome)
                .description("Outbound HTTP_CALL attempts eligible for bounded retry by method and outcome")
                .register(registry)
                .increment();
    }

    public void recordHttpGovernance(String outcome) {
        String safeOutcome = switch (outcome == null ? "" : outcome.trim().toUpperCase(Locale.ROOT)) {
            case "AUTHORIZED", "APPROVAL_REQUIRED", "DENIED", "UNAVAILABLE", "ERROR" ->
                    outcome.trim().toUpperCase(Locale.ROOT);
            default -> "OTHER";
        };
        Counter.builder("orynx.dag.http.governance")
                .tag("outcome", safeOutcome)
                .description("Outbound HTTP_CALL governance authorization decisions by bounded outcome")
                .register(registry)
                .increment();
    }

    private String normalizeHttpOutcomeTag(String outcome) {
        if (outcome == null) {
            return "OTHER";
        }
        String norm = outcome.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "NOT_DISPATCHED", "PROVIDER_ACCEPTED", "PROVIDER_REJECTED",
                 "RETRYABLE_PROVIDER_RESPONSE", "OUTCOME_UNKNOWN" -> norm;
            default -> "OTHER";
        };
    }

    private String normalizeHttpErrorCategoryTag(String category) {
        if (category == null) {
            return "OTHER";
        }
        String norm = category.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "DNS", "SSRF", "SECRET", "VALIDATION", "CONNECT", "TIMEOUT", "NETWORK",
                 "FRAMING", "SIZE_CAP", "REDIRECT", "BULKHEAD", "CIRCUIT_OPEN",
                 "GOVERNANCE", "HTTP_4XX", "HTTP_5XX", "INTERNAL" -> norm;
            default -> "OTHER";
        };
    }

    public void recordDagTaskRetryDelay(String taskType, long delayMs, boolean retryAfterUsed) {
        String safeType = normalizeTaskTypeTag(taskType);
        String source = retryAfterUsed ? "RETRY_AFTER" : "BACKOFF";
        Timer.builder("orynx.dag.task.retry.delay")
                .tag("task_type", safeType)
                .tag("delay_source", source)
                .description("Bounded retry backoff wait duration before task retry attempt")
                .register(registry)
                .record(Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    public void recordDagTaskRetryOutcome(String taskType, String outcome) {
        String safeType = normalizeTaskTypeTag(taskType);
        String safeOutcome = normalizeRetryOutcomeTag(outcome);
        Counter.builder("orynx.dag.task.retry.outcomes")
                .tag("task_type", safeType)
                .tag("outcome", safeOutcome)
                .description("DAG task retry outcomes (SUCCEEDED_AFTER_RETRY, EXHAUSTED, CANCELLED_DURING_BACKOFF, FENCED_DURING_BACKOFF, PAUSED_DURING_BACKOFF, SHUTDOWN_DURING_BACKOFF)")
                .register(registry)
                .increment();
    }

    private static String normalizeTaskTypeTag(String taskType) {
        if (taskType == null || taskType.isBlank()) {
            return "NOOP";
        }
        String normalized = taskType.trim().toUpperCase(Locale.ROOT);
        return KNOWN_TASK_TYPES.contains(normalized) ? normalized : "OTHER";
    }

    private static String normalizeDagOutcomeTag(String outcome) {
        if (outcome == null || outcome.isBlank()) {
            return "UNKNOWN";
        }
        String normalized = outcome.trim().toUpperCase(Locale.ROOT);
        return KNOWN_DAG_OUTCOMES.contains(normalized) ? normalized : "OTHER";
    }

    private static String normalizeRetryOutcomeTag(String outcome) {
        if (outcome == null || outcome.isBlank()) {
            return "UNKNOWN";
        }
        String normalized = outcome.trim().toUpperCase(Locale.ROOT);
        return KNOWN_RETRY_OUTCOMES.contains(normalized) ? normalized : "OTHER";
    }

    private String normalizeHttpMethodTag(String method) {
        if (method == null) {
            return "OTHER";
        }
        return switch (method.trim().toUpperCase()) {
            case "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS" -> method.trim().toUpperCase();
            default -> "OTHER";
        };
    }

    public void recordDagRecovery() {
        dagRecoveries.increment();
    }

    public void recordCheckpointDurationNanos(long durationNanos) {
        checkpointDuration.record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }

    public void incrementActiveDagTasks() {
        activeDagTasks.incrementAndGet();
    }

    public void decrementActiveDagTasks() {
        activeDagTasks.updateAndGet(v -> Math.max(0, v - 1));
    }

    public void recordTaskResult(boolean success, int attempts) {
        if (success) {
            attemptsSucceeded.increment();
        } else {
            attemptsFailed.increment();
        }
        if (attempts > 1) {
            taskRetries.increment(attempts - 1);
        }
    }

    public void recordWorkerFenced() {
        workerFenced.increment();
    }

    public void recordWorkerRejected() {
        workerRejected.increment();
    }

    public void recordExecutionDuration(boolean success, long durationMs) {
        long safeMs = Math.max(0L, durationMs);
        if (success) {
            executionSuccessDuration.record(safeMs, TimeUnit.MILLISECONDS);
        } else {
            executionFailureDuration.record(safeMs, TimeUnit.MILLISECONDS);
        }
    }

    public void updatePoolStats(int active, int queued) {
        activeWorkers.set(Math.max(0, active));
        queuedExecutions.set(Math.max(0, queued));
    }

    public void updateAssignedPartitions(String topic, int count) {
        String boundedTopic = normalizeKafkaTopicTag(topic);
        AtomicInteger holder = assignedPartitionsByTopic.computeIfAbsent(boundedTopic, t -> {
            AtomicInteger gaugeVal = new AtomicInteger(0);
            Gauge.builder("orynx.execution.kafka.assigned.partitions", gaugeVal, AtomicInteger::get)
                    .tag("topic", t)
                    .description("Number of Kafka partitions currently assigned to this execution-service instance")
                    .register(registry);
            return gaugeVal;
        });
        holder.set(Math.max(0, count));
    }

    public void recordKafkaRebalance(String event) {
        String safeEvent = switch (event == null ? "" : event.trim().toLowerCase()) {
            case "assigned", "revoked", "lost" -> event.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.execution.kafka.rebalances")
                .tag("event", safeEvent)
                .description("Total Kafka consumer group rebalance callbacks observed by this execution-service instance")
                .register(registry)
                .increment();
    }

    public void recordKafkaTopologyWarning(String reason) {
        String safeReason = switch (reason == null ? "" : reason.trim().toLowerCase()) {
            case "concurrency_exceeds_partitions", "provisioning_failed" -> reason.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.execution.kafka.topology.warnings")
                .tag("reason", safeReason)
                .description("Total Kafka execution topology verification warnings or provisioning failures")
                .register(registry)
                .increment();
    }

    public void recordLeaseAcquisition(String outcome) {
        String safeOutcome = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "acquired", "reclaimed", "rejected" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.execution.lease.acquisitions")
                .tag("outcome", safeOutcome)
                .description("Total execution lease acquisition attempts by bounded outcome")
                .register(registry)
                .increment();
    }

    public void recordLeaseHeartbeat(String outcome) {
        String safeOutcome = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "succeeded", "fenced" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.execution.lease.heartbeats")
                .tag("outcome", safeOutcome)
                .description("Total execution lease heartbeat attempts by bounded outcome")
                .register(registry)
                .increment();
    }

    public void recordRecoveryAttempt(String outcome) {
        String safeOutcome = switch (outcome == null ? "" : outcome.trim().toLowerCase()) {
            case "reclaimed", "failed_max_attempts", "skipped" -> outcome.trim().toLowerCase();
            default -> "other";
        };
        Counter.builder("orynx.execution.recovery.attempts")
                .tag("outcome", safeOutcome)
                .description("Total abandoned workflow recovery attempts by bounded outcome")
                .register(registry)
                .increment();
    }

    public void recordRuntimeExecution(String runtimeType, String outcome, String failureCategory, long durationMs) {
        String safeType = switch (runtimeType == null ? "" : runtimeType.trim().toUpperCase(Locale.ROOT)) {
            case "PYTHON", "BROWSER", "DOCKER", "TERMINAL" -> runtimeType.trim().toUpperCase(Locale.ROOT);
            default -> "UNKNOWN";
        };
        String safeOutcome = switch (outcome == null ? "" : outcome.trim().toUpperCase(Locale.ROOT)) {
            case "SUCCESS", "FAILED", "CANCELLED", "TIMEOUT", "HITL_REQUIRED" -> outcome.trim().toUpperCase(Locale.ROOT);
            default -> "FAILED";
        };
        String safeCategory = switch (failureCategory == null ? "NONE" : failureCategory.trim().toUpperCase(Locale.ROOT)) {
            case "NONE", "RUNTIME_DISABLED", "INVALID_INPUT", "POLICY_DENIED", "SSRF_BLOCKED",
                    "HITL_REQUIRED", "RESOURCE_LIMIT", "TIMEOUT", "CANCELLED", "ISOLATION_ERROR",
                    "EXECUTION_ERROR" -> (failureCategory == null || failureCategory.isBlank()
                    ? "NONE" : failureCategory.trim().toUpperCase(Locale.ROOT));
            default -> "OTHER";
        };
        Counter.builder("orynx.runtime.executions.total")
                .tag("runtime_type", safeType)
                .tag("outcome", safeOutcome)
                .tag("failure_category", safeCategory)
                .description("Total execution runtime invocations by bounded type, outcome, and failure category")
                .register(registry)
                .increment();
        if (durationMs >= 0) {
            Timer.builder("orynx.runtime.execution.duration")
                    .tag("runtime_type", safeType)
                    .tag("outcome", safeOutcome)
                    .description("Duration of execution runtime invocations")
                    .register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }
    }

    private String normalizeKafkaTopicTag(String topic) {
        if (topic == null || topic.isBlank()) {
            return "other";
        }
        String trimmed = topic.trim();
        return KNOWN_KAFKA_TOPICS.contains(trimmed) ? trimmed : "other";
    }
}
