package com.orynx.execution.handler;

import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * Durable scheduled Wait node.
 * Computes wake-up duration (from `durationSeconds` or ISO-8601 `resumeAt`) and pauses
 * the execution via WorkflowExecutionPausedEvent with `expectedSignalName = "timer_wait_<taskKey>"`.
 * Zero worker threads sleep; orchestrator's HumanWaitTimeoutScanner durably resumes the workflow
 * when `expiresAt` is reached, surviving process restarts.
 */
@Component
public class WaitTaskHandler implements TaskHandler {

    public static final String TIMER_SIGNAL_PREFIX = "timer_wait_";
    private static final long MIN_WAIT_SECONDS = 10L;
    private static final long MAX_WAIT_SECONDS = 30L * 24L * 3600L;

    @Override
    public String getTaskType() {
        return "WAIT";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();

        Long delaySeconds = null;
        Instant wakeUpAt = null;

        if (cfg.get("durationSeconds") instanceof Number num) {
            delaySeconds = num.longValue();
            wakeUpAt = Instant.now().plusSeconds(delaySeconds);
        } else if (cfg.get("resumeAt") instanceof String resumeStr && !resumeStr.isBlank()) {
            try {
                wakeUpAt = Instant.parse(resumeStr.trim());
                delaySeconds = Math.max(MIN_WAIT_SECONDS, Duration.between(Instant.now(), wakeUpAt).getSeconds());
            } catch (Exception e) {
                return TaskHandlerResult.nonRetryableFailed("WAIT resumeAt must be valid ISO-8601 timestamp");
            }
        } else {
            return TaskHandlerResult.nonRetryableFailed("WAIT requires 'durationSeconds' or 'resumeAt'");
        }

        if (delaySeconds < MIN_WAIT_SECONDS || delaySeconds > MAX_WAIT_SECONDS) {
            return TaskHandlerResult.nonRetryableFailed(
                    "WAIT duration must be between " + MIN_WAIT_SECONDS + " and " + MAX_WAIT_SECONDS + " seconds");
        }

        String sanitizedKey = context.getTaskKey().replaceAll("[^A-Za-z0-9._-]", "_");
        String signalName = TIMER_SIGNAL_PREFIX + sanitizedKey;
        if (signalName.length() > 64) {
            signalName = signalName.substring(0, 64);
        }

        WorkflowExecutionPausedEvent.HumanWaitSpec spec = WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                .taskKey(context.getTaskKey())
                .waitType("SIGNAL")
                .prompt("Scheduled durable wait until " + wakeUpAt)
                .expectedSignalName(signalName)
                .timeoutSeconds(delaySeconds)
                .build();

        return TaskHandlerResult.pauseForHumanWait(spec);
    }
}
