package com.orynx.execution.handler;

import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import lombok.Builder;
import lombok.Getter;

import java.util.Collections;
import java.util.Map;

@Getter
@Builder
public class TaskHandlerResult {

    private final boolean success;

    @Builder.Default
    private final Map<String, Object> output = Collections.emptyMap();

    private final String errorMessage;

    @Builder.Default
    private final boolean retryable = true;

    private final Long retryAfterMs;

    @Builder.Default
    private final boolean pauseRequested = false;

    private final WorkflowExecutionPausedEvent.HumanWaitSpec humanWaitSpec;

    public static TaskHandlerResult ok(Map<String, Object> output) {
        return TaskHandlerResult.builder()
                .success(true)
                .retryable(false)
                .output(output != null ? output : Collections.emptyMap())
                .build();
    }

    public static TaskHandlerResult pauseForHumanWait(WorkflowExecutionPausedEvent.HumanWaitSpec humanWaitSpec) {
        return TaskHandlerResult.builder()
                .success(true)
                .retryable(false)
                .pauseRequested(true)
                .humanWaitSpec(humanWaitSpec)
                .build();
    }

    public static TaskHandlerResult failed(String errorMessage) {
        return failed(errorMessage, null);
    }

    public static TaskHandlerResult failed(String errorMessage, Long retryAfterMs) {
        return TaskHandlerResult.builder()
                .success(false)
                .retryable(true)
                .retryAfterMs(retryAfterMs)
                .errorMessage(errorMessage != null ? errorMessage : "Task execution failed")
                .build();
    }

    public static TaskHandlerResult nonRetryableFailed(String errorMessage) {
        return TaskHandlerResult.builder()
                .success(false)
                .retryable(false)
                .errorMessage(errorMessage != null ? errorMessage : "Task execution failed")
                .build();
    }
}
