package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * Deterministic Data Mapping & Transformation node.
 * Maps resolved source values into structured nested target objects with strict type
 * validation/conversion (STRING, NUMBER, BOOLEAN, ARRAY, OBJECT, ANY), defaults, and required checks.
 * Zero scripting or arbitrary code evaluation.
 */
@Component
public class DataMapTaskHandler implements TaskHandler {

    public static final Set<String> ALLOWED_TYPES = Set.of("STRING", "NUMBER", "BOOLEAN", "ARRAY", "OBJECT", "ANY");
    private static final int MAX_MAPPINGS = 64;

    @Override
    public String getTaskType() {
        return "DATA_MAP";
    }

    @Override
    @SuppressWarnings("unchecked")
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawMappings = cfg.get("mappings");
        if (!(rawMappings instanceof List<?> mappings) || mappings.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("DATA_MAP requires a non-empty 'mappings' list");
        }
        if (mappings.size() > MAX_MAPPINGS) {
            return TaskHandlerResult.nonRetryableFailed("DATA_MAP exceeds maximum mapping count of " + MAX_MAPPINGS);
        }

        Map<String, Object> mapped = new LinkedHashMap<>();
        int applied = 0;

        for (Object item : mappings) {
            if (!(item instanceof Map<?, ?> rule)) {
                return TaskHandlerResult.nonRetryableFailed("DATA_MAP entry must be an object");
            }
            Object rawTarget = rule.get("target");
            if (!(rawTarget instanceof String targetPath) || targetPath.isBlank()) {
                return TaskHandlerResult.nonRetryableFailed("DATA_MAP entry requires non-blank 'target'");
            }
            String type = String.valueOf(rule.get("type") != null ? rule.get("type") : "ANY")
                    .trim()
                    .toUpperCase(Locale.ROOT);
            if (!ALLOWED_TYPES.contains(type)) {
                return TaskHandlerResult.nonRetryableFailed("DATA_MAP unsupported type '" + type + "' for target '" + targetPath + "'");
            }

            boolean required = Boolean.TRUE.equals(rule.get("required"));
            Object value = rule.get("source");
            if (value == null && rule.containsKey("defaultValue")) {
                value = rule.get("defaultValue");
            }
            if (value == null) {
                if (required) {
                    return TaskHandlerResult.nonRetryableFailed("DATA_MAP required target '" + targetPath + "' resolved to null/missing");
                }
                setNestedPath(mapped, targetPath.trim(), null);
                applied++;
                continue;
            }

            Object coerced;
            try {
                coerced = coerceType(value, type, targetPath);
            } catch (IllegalArgumentException ex) {
                return TaskHandlerResult.nonRetryableFailed(ex.getMessage());
            }
            setNestedPath(mapped, targetPath.trim(), coerced);
            applied++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mapped", mapped);
        out.put("fieldCount", applied);
        out.putAll(mapped);
        return TaskHandlerResult.ok(out);
    }

    private static Object coerceType(Object value, String type, String targetPath) {
        return switch (type) {
            case "ANY" -> value;
            case "STRING" -> String.valueOf(value);
            case "NUMBER" -> {
                if (value instanceof Number n) yield n;
                try {
                    yield new BigDecimal(String.valueOf(value).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("DATA_MAP target '" + targetPath + "' cannot convert '" + value + "' to NUMBER");
                }
            }
            case "BOOLEAN" -> {
                if (value instanceof Boolean b) yield b;
                String s = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
                if ("true".equals(s)) yield Boolean.TRUE;
                if ("false".equals(s)) yield Boolean.FALSE;
                throw new IllegalArgumentException("DATA_MAP target '" + targetPath + "' cannot convert '" + value + "' to BOOLEAN");
            }
            case "ARRAY" -> {
                if (value instanceof List<?> l) yield l;
                throw new IllegalArgumentException("DATA_MAP target '" + targetPath + "' expected ARRAY");
            }
            case "OBJECT" -> {
                if (value instanceof Map<?, ?> m) yield m;
                throw new IllegalArgumentException("DATA_MAP target '" + targetPath + "' expected OBJECT");
            }
            default -> value;
        };
    }

    @SuppressWarnings("unchecked")
    private static void setNestedPath(Map<String, Object> root, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> curr = root;
        for (int i = 0; i < parts.length - 1; i++) {
            String segment = parts[i].trim();
            if (segment.isEmpty()) continue;
            Object next = curr.get(segment);
            if (!(next instanceof Map<?, ?>)) {
                Map<String, Object> child = new LinkedHashMap<>();
                curr.put(segment, child);
                curr = child;
            } else {
                curr = (Map<String, Object>) next;
            }
        }
        curr.put(parts[parts.length - 1].trim(), value);
    }
}
