package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Deterministic Merge node combining outputs from multiple upstream DAG branches.
 *
 * Supported modes:
 * - COMBINE_OBJECTS (default): merges upstream maps into a single object (conflictStrategy: LAST_WINS | PREFIX_TASK_KEY).
 * - COLLECT_ARRAY: collects each upstream output as an entry { taskKey, output } in a list.
 * - FIRST_COMPLETED: selects the first deterministic upstream output (by sorted taskKey).
 */
@Component
public class MergeTaskHandler implements TaskHandler {

    public static final Set<String> ALLOWED_MODES = Set.of("COMBINE_OBJECTS", "COLLECT_ARRAY", "FIRST_COMPLETED");

    @Override
    public String getTaskType() {
        return "MERGE";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        String mode = String.valueOf(cfg.getOrDefault("mode", "COMBINE_OBJECTS"))
                .trim()
                .toUpperCase(Locale.ROOT);
        if (!ALLOWED_MODES.contains(mode)) {
            return TaskHandlerResult.nonRetryableFailed("Unsupported MERGE mode: " + mode);
        }

        String conflictStrategy = String.valueOf(cfg.getOrDefault("conflictStrategy", "LAST_WINS"))
                .trim()
                .toUpperCase(Locale.ROOT);

        Map<String, Map<String, Object>> upstream = context.getUpstreamOutputs() != null
                ? context.getUpstreamOutputs()
                : Collections.emptyMap();

        // Deterministic ordering by taskKey
        TreeMap<String, Map<String, Object>> sorted = new TreeMap<>(upstream);
        List<String> sources = new ArrayList<>(sorted.keySet());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("sourceCount", sources.size());
        out.put("sources", sources);

        switch (mode) {
            case "COMBINE_OBJECTS" -> {
                Map<String, Object> merged = new LinkedHashMap<>();
                for (Map.Entry<String, Map<String, Object>> entry : sorted.entrySet()) {
                    if (entry.getValue() == null) continue;
                    if ("PREFIX_TASK_KEY".equals(conflictStrategy)) {
                        merged.put(entry.getKey(), entry.getValue());
                    } else {
                        merged.putAll(entry.getValue());
                    }
                }
                out.put("merged", merged);
            }
            case "COLLECT_ARRAY" -> {
                List<Map<String, Object>> items = new ArrayList<>();
                for (Map.Entry<String, Map<String, Object>> entry : sorted.entrySet()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("taskKey", entry.getKey());
                    item.put("output", entry.getValue() != null ? entry.getValue() : Map.of());
                    items.add(item);
                }
                out.put("merged", items);
            }
            case "FIRST_COMPLETED" -> {
                if (sorted.isEmpty()) {
                    out.put("merged", Map.of());
                } else {
                    var first = sorted.firstEntry();
                    out.put("selectedSource", first.getKey());
                    out.put("merged", first.getValue() != null ? first.getValue() : Map.of());
                }
            }
        }
        return TaskHandlerResult.ok(out);
    }
}
