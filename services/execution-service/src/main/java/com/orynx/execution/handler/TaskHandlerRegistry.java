package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry of pluggable deterministic and opt-in simulated task handlers.
 */
@Component
public class TaskHandlerRegistry {

    private final Map<String, TaskHandler> handlers = new ConcurrentHashMap<>();

    public TaskHandlerRegistry(List<TaskHandler> handlerList) {
        if (handlerList != null) {
            for (TaskHandler handler : handlerList) {
                if (handler == null) {
                    continue;
                }
                String rawType = handler.getTaskType();
                if (rawType == null || rawType.isBlank()) {
                    throw new IllegalArgumentException(
                            "TaskHandler " + handler.getClass().getName() + " must declare a non-blank taskType");
                }
                String normalized = rawType.trim().toUpperCase(Locale.ROOT);
                TaskHandler previous = handlers.putIfAbsent(normalized, handler);
                if (previous != null) {
                    throw new IllegalStateException(
                            "Duplicate TaskHandler registration for taskType '" + normalized + "': "
                                    + previous.getClass().getName() + " and " + handler.getClass().getName());
                }
            }
        }
    }

    public TaskHandler resolve(String taskType) {
        String normalized = normalizeTaskType(taskType);
        TaskHandler handler = handlers.get(normalized);
        if (handler == null) {
            throw new IllegalArgumentException("Unsupported taskType: '" + normalized + "'");
        }
        return handler;
    }

    public boolean supports(String taskType) {
        return handlers.containsKey(normalizeTaskType(taskType));
    }

    private static String normalizeTaskType(String taskType) {
        return (taskType == null || taskType.isBlank())
                ? "NOOP"
                : taskType.trim().toUpperCase(Locale.ROOT);
    }

    public Set<String> registeredTypes() {
        return Set.copyOf(handlers.keySet());
    }
}
