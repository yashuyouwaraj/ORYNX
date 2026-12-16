package com.orynx.execution.handler;

import com.orynx.execution.dag.DagConditionEvaluator;
import com.orynx.execution.dag.DagDataflowResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * Bounded collection Loop node (max 1000 iterations).
 * Supports COLLECT, MAP_FIELDS, FILTER, REDUCE_SUM, REDUCE_COUNT, optional breakCondition,
 * and cooperative cancellation checks on every iteration.
 */
@Component
public class LoopTaskHandler implements TaskHandler {

    public static final int HARD_MAX_ITERATIONS = 1000;
    public static final Set<String> ALLOWED_MODES = Set.of("COLLECT", "MAP_FIELDS", "FILTER", "REDUCE_SUM", "REDUCE_COUNT");

    @Override
    public String getTaskType() {
        return "LOOP";
    }

    @Override
    @SuppressWarnings("unchecked")
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawItems = cfg.get("items");
        if (rawItems == null) {
            return TaskHandlerResult.nonRetryableFailed("LOOP requires 'items' array");
        }
        if (!(rawItems instanceof List<?> items)) {
            return TaskHandlerResult.nonRetryableFailed("LOOP 'items' must be a JSON array");
        }

        int maxIterations = HARD_MAX_ITERATIONS;
        if (cfg.get("maxIterations") instanceof Number n) {
            maxIterations = n.intValue();
        }
        if (maxIterations < 1 || maxIterations > HARD_MAX_ITERATIONS) {
            return TaskHandlerResult.nonRetryableFailed(
                    "LOOP maxIterations must be between 1 and " + HARD_MAX_ITERATIONS);
        }

        String mode = String.valueOf(cfg.getOrDefault("mode", "COLLECT"))
                .trim()
                .toUpperCase(Locale.ROOT);
        if (!ALLOWED_MODES.contains(mode)) {
            return TaskHandlerResult.nonRetryableFailed("Unsupported LOOP mode: " + mode);
        }

        String fieldPath = cfg.get("fieldPath") != null ? String.valueOf(cfg.get("fieldPath")).trim() : null;
        Map<String, Object> breakCondition = cfg.get("breakCondition") instanceof Map<?, ?> bc
                ? (Map<String, Object>) bc
                : null;
        Map<String, Object> filterCondition = cfg.get("filterCondition") instanceof Map<?, ?> fc
                ? (Map<String, Object>) fc
                : null;

        int limit = Math.min(items.size(), maxIterations);
        boolean truncated = items.size() > maxIterations;
        boolean brokeEarly = false;

        List<Object> results = new ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        int processed = 0;

        for (int i = 0; i < limit; i++) {
            if (context.isCancelled()) {
                return TaskHandlerResult.nonRetryableFailed("LOOP cancelled at iteration " + i);
            }
            Object item = items.get(i);
            Map<String, Object> iterInput = new LinkedHashMap<>();
            if (context.getExecutionInput() != null) {
                iterInput.putAll(context.getExecutionInput());
            }
            iterInput.put("item", item);
            iterInput.put("index", i);

            if (breakCondition != null && !breakCondition.isEmpty()) {
                boolean shouldBreak = DagConditionEvaluator.evaluate(
                        breakCondition,
                        context.getAncestorKeys(),
                        context.getUpstreamOutputs(),
                        iterInput,
                        context.getExecutionMemory(),
                        context.getAgentProfile(),
                        context.getAgentMemory()
                );
                if (shouldBreak) {
                    brokeEarly = true;
                    break;
                }
            }

            processed++;
            switch (mode) {
                case "COLLECT" -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("index", i);
                    entry.put("item", item);
                    results.add(entry);
                }
                case "MAP_FIELDS" -> {
                    Object extracted = (fieldPath != null && !fieldPath.isEmpty())
                            ? extractField(item, fieldPath)
                            : item;
                    results.add(extracted);
                }
                case "FILTER" -> {
                    boolean keep = filterCondition == null || filterCondition.isEmpty() || DagConditionEvaluator.evaluate(
                            filterCondition,
                            context.getAncestorKeys(),
                            context.getUpstreamOutputs(),
                            iterInput,
                            context.getExecutionMemory(),
                            context.getAgentProfile(),
                            context.getAgentMemory()
                    );
                    if (keep) {
                        results.add(item);
                    }
                }
                case "REDUCE_SUM" -> {
                    Object val = (fieldPath != null && !fieldPath.isEmpty())
                            ? extractField(item, fieldPath)
                            : item;
                    if (val instanceof Number num) {
                        sum = sum.add(new BigDecimal(num.toString()));
                    } else if (val != null) {
                        try {
                            sum = sum.add(new BigDecimal(String.valueOf(val).trim()));
                        } catch (NumberFormatException ignored) {
                            // non-numeric skipped deterministically
                        }
                    }
                }
                case "REDUCE_COUNT" -> {
                    results.add(item);
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("totalItems", items.size());
        out.put("itemsProcessed", processed);
        out.put("truncated", truncated);
        out.put("brokeEarly", brokeEarly);
        out.put("lastIndex", processed > 0 ? processed - 1 : -1);
        out.put("results", results);
        if ("REDUCE_SUM".equals(mode)) {
            out.put("accumulator", sum);
        } else if ("REDUCE_COUNT".equals(mode)) {
            out.put("accumulator", processed);
        } else {
            out.put("accumulator", results.size());
        }
        return TaskHandlerResult.ok(out);
    }

    private static Object extractField(Object item, String path) {
        if (item == null) return null;
        Object resolved = DagDataflowResolver.navigatePath(item, path);
        return resolved == DagDataflowResolver.MissingValue.INSTANCE ? null : resolved;
    }
}
