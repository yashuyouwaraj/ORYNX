package com.orynx.execution.handler;

import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Step 61: Declarative DAG Human-in-the-Loop task handler.
 * Validates the resolved HUMAN_WAIT config and signals DagExecutionCoordinator to pause
 * the execution and emit a durable WorkflowExecutionPausedEvent carrying the HumanWaitSpec.
 */
@Component
public class HumanWaitTaskHandler implements TaskHandler {

    private static final long MIN_TIMEOUT_SECONDS = 10L;
    private static final long MAX_TIMEOUT_SECONDS = 30L * 24L * 3600L;
    private static final Pattern SIGNAL_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");

    @Override
    public String getTaskType() {
        return "HUMAN_WAIT";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> config = context.getConfig();
        if (config == null || config.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("HUMAN_WAIT task requires non-empty config");
        }

        Object rawWaitType = config.get("waitType");
        if (!(rawWaitType instanceof String waitTypeStr) || waitTypeStr.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("HUMAN_WAIT task requires waitType (APPROVAL or SIGNAL)");
        }
        String waitType = waitTypeStr.trim().toUpperCase(Locale.ROOT);
        if (!"APPROVAL".equals(waitType) && !"SIGNAL".equals(waitType)) {
            return TaskHandlerResult.nonRetryableFailed("Unsupported HUMAN_WAIT waitType: " + waitType);
        }

        Object rawPrompt = config.get("prompt");
        if (!(rawPrompt instanceof String promptStr) || promptStr.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("HUMAN_WAIT task requires a non-blank prompt");
        }
        String prompt = promptStr.trim();
        if (prompt.length() > 1000) {
            prompt = prompt.substring(0, 1000);
        }

        String expectedSignalName = null;
        Object rawSignal = config.get("expectedSignalName");
        if ("SIGNAL".equals(waitType)) {
            if (!(rawSignal instanceof String sigStr) || sigStr.isBlank()) {
                return TaskHandlerResult.nonRetryableFailed("HUMAN_WAIT SIGNAL task requires expectedSignalName");
            }
            String trimmedSig = sigStr.trim();
            if (!SIGNAL_TOKEN_PATTERN.matcher(trimmedSig).matches()) {
                return TaskHandlerResult.nonRetryableFailed("Invalid expectedSignalName format: " + trimmedSig);
            }
            expectedSignalName = trimmedSig.toLowerCase(Locale.ROOT);
        } else if (rawSignal != null && !String.valueOf(rawSignal).isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("expectedSignalName is only allowed for SIGNAL waits");
        }

        Long timeoutSeconds = null;
        Object rawTimeout = config.get("timeoutSeconds");
        if (rawTimeout != null) {
            if (!(rawTimeout instanceof Number num)) {
                return TaskHandlerResult.nonRetryableFailed("timeoutSeconds must be an integer");
            }
            long sec = num.longValue();
            if (sec < MIN_TIMEOUT_SECONDS || sec > MAX_TIMEOUT_SECONDS) {
                return TaskHandlerResult.nonRetryableFailed(
                        "timeoutSeconds must be between " + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS);
            }
            timeoutSeconds = sec;
        }

        WorkflowExecutionPausedEvent.HumanWaitSpec spec = WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                .taskKey(context.getTaskKey())
                .waitType(waitType)
                .prompt(prompt)
                .expectedSignalName(expectedSignalName)
                .timeoutSeconds(timeoutSeconds)
                .build();

        return TaskHandlerResult.pauseForHumanWait(spec);
    }
}
