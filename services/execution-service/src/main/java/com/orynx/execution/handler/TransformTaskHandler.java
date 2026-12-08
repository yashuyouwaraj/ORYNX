package com.orynx.execution.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.dag.DagDataflowResolver;
import com.orynx.execution.dag.DagExecutionProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Narrowly scoped, deterministic data transformation handler.
 * Supports only fixed, safe operations (UPPERCASE, LOWERCASE, CONCAT, PICK_KEYS, MERGE_UPSTREAM, JSON_EXTRACT)
 * with zero scripting, expression evaluation, or shell execution.
 */
@Component
public class TransformTaskHandler implements TaskHandler {

    public static final int DEFAULT_MAX_PARTS = 256;
    public static final int DEFAULT_MAX_STRING_CHARS = 16_384;
    public static final int DEFAULT_MAX_MERGED_KEYS = 256;
    public static final int DEFAULT_MAX_JSON_SOURCE_BYTES = 32_768;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final int maxParts;

    public TransformTaskHandler() {
        this(DEFAULT_MAX_PARTS);
    }

    @Autowired
    public TransformTaskHandler(DagExecutionProperties properties) {
        this(properties != null && properties.getMaxTransformParts() > 0
                ? properties.getMaxTransformParts()
                : DEFAULT_MAX_PARTS);
    }

    public TransformTaskHandler(int maxParts) {
        this.maxParts = maxParts > 0 ? maxParts : DEFAULT_MAX_PARTS;
    }

    @Override
    public String getTaskType() {
        return "TRANSFORM";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        String op = String.valueOf(cfg.getOrDefault("operation", "MERGE_UPSTREAM"))
                .trim()
                .toUpperCase(Locale.ROOT);

        Map<String, Object> out = new LinkedHashMap<>();
        switch (op) {
            case "UPPERCASE" -> {
                String value = String.valueOf(cfg.getOrDefault("value", ""));
                if (value.length() > DEFAULT_MAX_STRING_CHARS) {
                    return TaskHandlerResult.nonRetryableFailed("TRANSFORM UPPERCASE input exceeds maximum length of " + DEFAULT_MAX_STRING_CHARS);
                }
                out.put("result", value.toUpperCase(Locale.ROOT));
            }
            case "LOWERCASE" -> {
                String value = String.valueOf(cfg.getOrDefault("value", ""));
                if (value.length() > DEFAULT_MAX_STRING_CHARS) {
                    return TaskHandlerResult.nonRetryableFailed("TRANSFORM LOWERCASE input exceeds maximum length of " + DEFAULT_MAX_STRING_CHARS);
                }
                out.put("result", value.toLowerCase(Locale.ROOT));
            }
            case "CONCAT" -> {
                String delimiter = String.valueOf(cfg.getOrDefault("delimiter", ","));
                if (delimiter.length() > 64) {
                    return TaskHandlerResult.nonRetryableFailed("TRANSFORM CONCAT delimiter exceeds maximum length of 64");
                }
                Object rawParts = cfg.get("parts");
                if (rawParts instanceof List<?> parts) {
                    if (parts.size() > this.maxParts) {
                        return TaskHandlerResult.nonRetryableFailed("TRANSFORM CONCAT exceeds maximum parts limit of " + this.maxParts);
                    }
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < parts.size(); i++) {
                        if (i > 0) {
                            sb.append(delimiter);
                        }
                        sb.append(parts.get(i));
                        if (sb.length() > DEFAULT_MAX_STRING_CHARS) {
                            return TaskHandlerResult.nonRetryableFailed("TRANSFORM CONCAT output exceeds maximum length of " + DEFAULT_MAX_STRING_CHARS);
                        }
                    }
                    out.put("result", sb.toString());
                } else {
                    out.put("result", "");
                }
            }
            case "PICK_KEYS" -> {
                Object rawKeys = cfg.get("keys");
                Map<String, Object> merged = mergeUpstream(context.getUpstreamOutputs());
                if (rawKeys instanceof List<?> keys) {
                    if (keys.size() > DEFAULT_MAX_MERGED_KEYS) {
                        return TaskHandlerResult.nonRetryableFailed("TRANSFORM PICK_KEYS exceeds maximum key limit of " + DEFAULT_MAX_MERGED_KEYS);
                    }
                    for (Object k : keys) {
                        String key = String.valueOf(k);
                        if (merged.containsKey(key)) {
                            out.put(key, merged.get(key));
                        }
                    }
                }
            }
            case "MERGE_UPSTREAM" -> {
                Map<String, Object> merged = mergeUpstream(context.getUpstreamOutputs());
                if (merged.size() > DEFAULT_MAX_MERGED_KEYS) {
                    return TaskHandlerResult.nonRetryableFailed("TRANSFORM MERGE_UPSTREAM exceeds maximum key limit of " + DEFAULT_MAX_MERGED_KEYS);
                }
                out.putAll(merged);
            }
            case "JSON_EXTRACT" -> {
                return executeJsonExtract(cfg);
            }
            default -> {
                return TaskHandlerResult.nonRetryableFailed("Unsupported TRANSFORM operation: " + op);
            }
        }
        return TaskHandlerResult.ok(out);
    }

    private TaskHandlerResult executeJsonExtract(Map<String, Object> cfg) {
        Object rawSource = cfg.get("source");
        Object rawPath = cfg.get("path");
        if (!(rawPath instanceof String path) || path.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("TRANSFORM JSON_EXTRACT requires a non-blank 'path'");
        }
        boolean required = !(cfg.get("required") instanceof Boolean b) || b;

        Object parsedRoot;
        if (rawSource instanceof Map<?, ?> || rawSource instanceof List<?>) {
            parsedRoot = rawSource;
        } else if (rawSource instanceof String jsonStr) {
            if (jsonStr.getBytes(StandardCharsets.UTF_8).length > DEFAULT_MAX_JSON_SOURCE_BYTES) {
                return TaskHandlerResult.nonRetryableFailed(
                        "TRANSFORM JSON_EXTRACT source exceeds maximum size of " + DEFAULT_MAX_JSON_SOURCE_BYTES + " bytes"
                );
            }
            try {
                parsedRoot = JSON_MAPPER.readValue(jsonStr, Object.class);
            } catch (Exception e) {
                return TaskHandlerResult.nonRetryableFailed("TRANSFORM JSON_EXTRACT failed: invalid JSON input");
            }
        } else {
            return TaskHandlerResult.nonRetryableFailed("TRANSFORM JSON_EXTRACT requires a JSON string, object, or array 'source'");
        }

        try {
            Object extracted = DagDataflowResolver.navigatePath(parsedRoot, path.trim());
            if (extracted == DagDataflowResolver.MissingValue.INSTANCE) {
                if (required) {
                    return TaskHandlerResult.nonRetryableFailed("TRANSFORM JSON_EXTRACT path not found: " + path.trim());
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("value", cfg.get("defaultValue"));
                return TaskHandlerResult.ok(out);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("value", extracted);
            return TaskHandlerResult.ok(out);
        } catch (DagDataflowResolver.DataflowResolutionException dre) {
            return TaskHandlerResult.nonRetryableFailed("TRANSFORM JSON_EXTRACT invalid path: " + dre.getMessage());
        }
    }

    private Map<String, Object> mergeUpstream(Map<String, Map<String, Object>> upstream) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (upstream != null) {
            for (Map.Entry<String, Map<String, Object>> entry : upstream.entrySet()) {
                if (entry.getValue() != null) {
                    merged.putAll(entry.getValue());
                }
            }
        }
        return merged;
    }
}
