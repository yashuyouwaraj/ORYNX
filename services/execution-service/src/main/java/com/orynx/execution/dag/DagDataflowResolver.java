package com.orynx.execution.dag;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safe, bounded, non-recursive inter-task dataflow expression resolver.
 *
 * Grammar:
 *   {{tasks.<taskKey>.output(.<segment>|[<index>])+}}
 *
 * Security invariants:
 * - Zero scripting, zero reflection, zero method invocation.
 * - Enforces ancestor-only references at runtime.
 * - Single-pass left-to-right substitution: upstream values are NEVER re-scanned,
 *   making second-order {{secret:...}} or recursive {{tasks....}} injection impossible.
 * - Enforces strict length, depth, array index, and resolved byte bounds.
 */
public final class DagDataflowResolver {

    public static final int MAX_EXPRESSION_LENGTH = 256;
    public static final int MAX_PATH_SEGMENTS = 8;
    public static final int MAX_ARRAY_INDEX = 9_999;
    public static final int MAX_EXPRESSIONS_PER_TASK = 64;
    public static final int MAX_RESOLVED_VALUE_BYTES = 16_384;

    private static final Pattern DATAFLOW_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{tasks\\.([A-Za-z0-9._-]{1,64})\\.output((?:\\.[A-Za-z0-9_-]{1,64}|\\[(?:0|[1-9][0-9]{0,3})\\])+)\\}\\}$"
    );
    private static final Pattern INPUT_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{input((?:\\.[A-Za-z0-9_-]{1,64}|\\[(?:0|[1-9][0-9]{0,3})\\])+)\\}\\}$"
    );
    private static final Pattern MEMORY_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{memory((?:\\.[A-Za-z0-9_-]{1,64}|\\[(?:0|[1-9][0-9]{0,3})\\])+)\\}\\}$"
    );
    private static final Pattern AGENT_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{agent((?:\\.[A-Za-z0-9_-]{1,64}|\\[(?:0|[1-9][0-9]{0,3})\\])+)\\}\\}$"
    );
    private static final Pattern AGENT_MEMORY_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{agentMemory((?:\\.[A-Za-z0-9_-]{1,64}|\\[(?:0|[1-9][0-9]{0,3})\\])+)\\}\\}$"
    );
    private static final Pattern PATH_TOKEN_PATTERN = Pattern.compile(
            "\\.([A-Za-z0-9_-]{1,64})|\\[(0|[1-9][0-9]{0,3})\\]"
    );
    private static final Pattern SECRET_EXPR_PATTERN = Pattern.compile(
            "^\\{\\{secret:([A-Za-z0-9._-]{1,64})\\}\\}$"
    );

    public enum MissingValue {
        INSTANCE
    }

    public static final class DataflowResolutionException extends RuntimeException {
        public DataflowResolutionException(String message) {
            super(message);
        }
    }

    private DagDataflowResolver() {}

    /**
     * Resolves all {{tasks.<key>.output.<path>}} expressions across a task config map.
     * Forbids {{secret:...}} placeholders (used for non-HTTP_CALL tasks).
     */
    public static Map<String, Object> resolveConfig(
            Map<String, Object> rawConfig,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey
    ) {
        return resolveConfig(rawConfig, allowedAncestors, outputsByTaskKey, Collections.emptyMap());
    }

    public static Map<String, Object> resolveConfig(
            Map<String, Object> rawConfig,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput
    ) {
        return resolveConfig(rawConfig, allowedAncestors, outputsByTaskKey, executionInput, Collections.emptyMap());
    }

    public static Map<String, Object> resolveConfig(
            Map<String, Object> rawConfig,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory
    ) {
        return resolveConfig(rawConfig, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, Collections.emptyMap(), Collections.emptyMap());
    }

    public static Map<String, Object> resolveConfig(
            Map<String, Object> rawConfig,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory
    ) {
        if (rawConfig == null || rawConfig.isEmpty()) {
            return Map.of();
        }
        int[] exprCount = new int[]{0};
        Object resolved = resolveValue(rawConfig, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, false, null, exprCount);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) resolved;
        return map;
    }

    /**
     * Resolves a single string template in ONE non-recursive left-to-right pass,
     * supporting {{tasks.<key>.output.<path>}}, {{input.<path>}}, and optional {{secret:<KEY>}}
     * callbacks (for HTTP_CALL). Upstream dataflow and input values are NEVER re-scanned for
     * secret or dataflow placeholders.
     */
    public static String resolveTemplateString(
            String template,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Function<String, String> secretLookup
    ) {
        return resolveTemplateString(template, allowedAncestors, outputsByTaskKey, Collections.emptyMap(), secretLookup);
    }

    public static String resolveTemplateString(
            String template,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Function<String, String> secretLookup
    ) {
        return resolveTemplateString(template, allowedAncestors, outputsByTaskKey, executionInput, Collections.emptyMap(), secretLookup);
    }

    public static String resolveTemplateString(
            String template,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Function<String, String> secretLookup
    ) {
        return resolveTemplateString(template, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, Collections.emptyMap(), Collections.emptyMap(), secretLookup);
    }

    public static String resolveTemplateString(
            String template,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            Function<String, String> secretLookup
    ) {
        if (template == null) {
            return null;
        }
        int[] exprCount = new int[]{0};
        Object result = resolveString(
                template, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, false, secretLookup, exprCount, true
        );
        return result != null ? String.valueOf(result) : "";
    }

    /**
     * Resolves an operand for a `when` condition predicate.
     * Missing paths return {@link MissingValue#INSTANCE} instead of throwing.
     * Secret placeholders are strictly forbidden.
     */
    public static Object resolveConditionOperand(
            Object operand,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey
    ) {
        return resolveConditionOperand(operand, allowedAncestors, outputsByTaskKey, Collections.emptyMap());
    }

    public static Object resolveConditionOperand(
            Object operand,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput
    ) {
        return resolveConditionOperand(operand, allowedAncestors, outputsByTaskKey, executionInput, Collections.emptyMap());
    }

    public static Object resolveConditionOperand(
            Object operand,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory
    ) {
        return resolveConditionOperand(operand, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, Collections.emptyMap(), Collections.emptyMap());
    }

    public static Object resolveConditionOperand(
            Object operand,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory
    ) {
        if (operand == null) {
            return null;
        }
        int[] exprCount = new int[]{0};
        if (operand instanceof String s) {
            return resolveString(s, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, true, null, exprCount, false);
        }
        if (operand instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolveConditionOperand(item, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory));
            }
            return out;
        }
        return operand;
    }

    /**
     * Navigates a strict dot/bracket JSON path (e.g. "customer.items[0].id") on a parsed
     * Map/List root. Returns {@link MissingValue#INSTANCE} when any segment is absent or
     * out of bounds. Throws {@link DataflowResolutionException} on malformed path syntax.
     */
    public static Object navigatePath(Object root, String path) {
        if (path == null || path.isBlank()) {
            throw new DataflowResolutionException("JSON path must not be blank");
        }
        String normalized = path.startsWith(".") || path.startsWith("[") ? path : "." + path;
        Matcher m = PATH_TOKEN_PATTERN.matcher(normalized);
        int pos = 0;
        List<Object> tokens = new ArrayList<>();

        // Pass 1: strictly validate complete path grammar, depth, and array index bounds
        while (m.find()) {
            if (m.start() != pos) {
                throw new DataflowResolutionException("Malformed JSON path segment near '" + path + "'");
            }
            pos = m.end();
            if (tokens.size() >= MAX_PATH_SEGMENTS) {
                throw new DataflowResolutionException("JSON path exceeds maximum depth of " + MAX_PATH_SEGMENTS);
            }
            String prop = m.group(1);
            String idxStr = m.group(2);
            if (prop != null) {
                tokens.add(prop);
            } else if (idxStr != null) {
                int idx = Integer.parseInt(idxStr);
                if (idx < 0 || idx > MAX_ARRAY_INDEX) {
                    throw new DataflowResolutionException("Array index out of bounds: " + idx);
                }
                tokens.add(idx);
            }
        }
        if (pos != normalized.length() || tokens.isEmpty()) {
            throw new DataflowResolutionException("Malformed JSON path '" + path + "'");
        }

        // Pass 2: traverse validated tokens
        Object current = root;
        for (Object token : tokens) {
            if (current == null || current == MissingValue.INSTANCE) {
                return MissingValue.INSTANCE;
            }
            if (token instanceof String prop) {
                if (current instanceof Map<?, ?> map && map.containsKey(prop)) {
                    current = map.get(prop);
                } else {
                    return MissingValue.INSTANCE;
                }
            } else if (token instanceof Integer idx) {
                if (current instanceof List<?> list && idx < list.size()) {
                    current = list.get(idx);
                } else {
                    return MissingValue.INSTANCE;
                }
            }
        }
        return current;
    }

    private static Object resolveValue(
            Object value,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            boolean allowMissing,
            Function<String, String> secretLookup,
            int[] exprCount
    ) {
        if (value instanceof String s) {
            return resolveString(s, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, allowMissing, secretLookup, exprCount, false);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String k = String.valueOf(entry.getKey());
                out.put(k, resolveValue(entry.getValue(), allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, allowMissing, secretLookup, exprCount));
            }
            return out;
        }
        if (value instanceof Collection<?> col) {
            List<Object> out = new ArrayList<>(col.size());
            for (Object item : col) {
                out.add(resolveValue(item, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, allowMissing, secretLookup, exprCount));
            }
            return out;
        }
        return value;
    }

    private static Object resolveString(
            String text,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            boolean allowMissing,
            Function<String, String> secretLookup,
            int[] exprCount,
            boolean forceStringResult
    ) {
        if (text == null || (!text.contains("{{") && !text.contains("\\{{"))) {
            return text;
        }

        // Check standalone expression (preserves native JSON type when !forceStringResult)
        if (!forceStringResult && text.startsWith("{{") && text.endsWith("}}")
                && text.indexOf("}}", 2) == text.length() - 2) {
            if (text.startsWith("{{secret:")) {
                if (secretLookup == null) {
                    throw new DataflowResolutionException("Secret placeholders are not permitted in this context");
                }
                Matcher sm = SECRET_EXPR_PATTERN.matcher(text);
                if (!sm.matches()) {
                    throw new DataflowResolutionException("Malformed secret placeholder");
                }
                return secretLookup.apply(sm.group(1));
            }
            if (text.startsWith("{{tasks.")) {
                return evaluateSingleExpression(text, allowedAncestors, outputsByTaskKey, allowMissing, exprCount);
            }
            if (text.startsWith("{{input.") || text.startsWith("{{input[")) {
                return evaluateSingleScopedMapExpression(text, executionInput, INPUT_EXPR_PATTERN, "input", allowMissing, exprCount);
            }
            if (text.startsWith("{{memory.") || text.startsWith("{{memory[")) {
                return evaluateSingleScopedMapExpression(text, executionMemory, MEMORY_EXPR_PATTERN, "memory", allowMissing, exprCount);
            }
            if (text.startsWith("{{agentMemory.") || text.startsWith("{{agentMemory[")) {
                return evaluateSingleScopedMapExpression(text, agentMemory, AGENT_MEMORY_EXPR_PATTERN, "agentMemory", allowMissing, exprCount);
            }
            if (text.startsWith("{{agent.") || text.startsWith("{{agent[")) {
                return evaluateSingleScopedMapExpression(text, agentProfile, AGENT_EXPR_PATTERN, "agent", allowMissing, exprCount);
            }
            throw new DataflowResolutionException("Unsupported expression syntax '" + text + "'");
        }

        // Single-pass left-to-right interpolation (NEVER re-scans substituted values)
        StringBuilder sb = new StringBuilder(text.length());
        int idx = 0;
        while (idx < text.length()) {
            int open = text.indexOf("{{", idx);
            if (open < 0) {
                sb.append(text, idx, text.length());
                break;
            }
            // Escaped literal `\{{` -> `{{` (odd number of preceding backslashes)
            int backslashes = 0;
            for (int p = open - 1; p >= idx && text.charAt(p) == '\\'; p--) {
                backslashes++;
            }
            if ((backslashes & 1) == 1) {
                sb.append(text, idx, open - 1);
                sb.append("{{");
                idx = open + 2;
                continue;
            }
            sb.append(text, idx, open);
            int close = text.indexOf("}}", open + 2);
            if (close < 0) {
                throw new DataflowResolutionException("Unclosed expression starting at index " + open);
            }
            String token = text.substring(open, close + 2);
            if (token.startsWith("{{secret:")) {
                if (secretLookup == null) {
                    throw new DataflowResolutionException("Secret placeholders are not permitted in this context");
                }
                Matcher sm = SECRET_EXPR_PATTERN.matcher(token);
                if (!sm.matches()) {
                    throw new DataflowResolutionException("Malformed secret placeholder");
                }
                String secretVal = secretLookup.apply(sm.group(1));
                sb.append(secretVal != null ? secretVal : "");
            } else if (token.startsWith("{{tasks.") || token.startsWith("{{input.") || token.startsWith("{{input[")
                    || token.startsWith("{{memory.") || token.startsWith("{{memory[")
                    || token.startsWith("{{agentMemory.") || token.startsWith("{{agentMemory[")
                    || token.startsWith("{{agent.") || token.startsWith("{{agent[")) {
                Object val;
                if (token.startsWith("{{tasks.")) {
                    val = evaluateSingleExpression(token, allowedAncestors, outputsByTaskKey, allowMissing, exprCount);
                } else if (token.startsWith("{{input.") || token.startsWith("{{input[")) {
                    val = evaluateSingleScopedMapExpression(token, executionInput, INPUT_EXPR_PATTERN, "input", allowMissing, exprCount);
                } else if (token.startsWith("{{memory.") || token.startsWith("{{memory[")) {
                    val = evaluateSingleScopedMapExpression(token, executionMemory, MEMORY_EXPR_PATTERN, "memory", allowMissing, exprCount);
                } else if (token.startsWith("{{agentMemory.") || token.startsWith("{{agentMemory[")) {
                    val = evaluateSingleScopedMapExpression(token, agentMemory, AGENT_MEMORY_EXPR_PATTERN, "agentMemory", allowMissing, exprCount);
                } else {
                    val = evaluateSingleScopedMapExpression(token, agentProfile, AGENT_EXPR_PATTERN, "agent", allowMissing, exprCount);
                }
                if (val == MissingValue.INSTANCE) {
                    if (allowMissing) {
                        return MissingValue.INSTANCE;
                    }
                    throw new DataflowResolutionException("Missing dataflow value for expression '" + token + "'");
                }
                if (val == null) {
                    throw new DataflowResolutionException("Null value cannot be interpolated into string for expression '" + token + "'");
                }
                if (val instanceof Map<?, ?> || val instanceof Collection<?>) {
                    throw new DataflowResolutionException(
                            "Non-scalar object/array cannot be interpolated into string for expression '" + token + "'"
                    );
                }
                sb.append(val);
            } else {
                throw new DataflowResolutionException("Unsupported expression syntax '" + token + "'");
            }
            if (sb.toString().getBytes(StandardCharsets.UTF_8).length > MAX_RESOLVED_VALUE_BYTES) {
                throw new DataflowResolutionException(
                        "Resolved dataflow string exceeds maximum limit of " + MAX_RESOLVED_VALUE_BYTES + " bytes"
                );
            }
            idx = close + 2;
        }
        return sb.toString();
    }

    private static Object evaluateSingleExpression(
            String expr,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            boolean allowMissing,
            int[] exprCount
    ) {
        if (++exprCount[0] > MAX_EXPRESSIONS_PER_TASK) {
            throw new DataflowResolutionException(
                    "Task exceeded maximum dataflow expression limit of " + MAX_EXPRESSIONS_PER_TASK
            );
        }
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new DataflowResolutionException(
                    "Dataflow expression exceeds maximum length of " + MAX_EXPRESSION_LENGTH
            );
        }
        Matcher m = DATAFLOW_EXPR_PATTERN.matcher(expr);
        if (!m.matches()) {
            throw new DataflowResolutionException("Malformed dataflow expression '" + expr + "'");
        }
        String refTaskKey = m.group(1);
        String pathPart = m.group(2);

        if (allowedAncestors == null || !allowedAncestors.contains(refTaskKey)) {
            throw new DataflowResolutionException(
                    "Dataflow expression references non-ancestor task '" + refTaskKey + "'"
            );
        }

        Map<String, Object> taskOutput = outputsByTaskKey != null ? outputsByTaskKey.get(refTaskKey) : null;
        if (taskOutput == null) {
            if (allowMissing) {
                return MissingValue.INSTANCE;
            }
            throw new DataflowResolutionException(
                    "Upstream task '" + refTaskKey + "' has no available output for expression '" + expr + "'"
            );
        }

        Object resolved = navigatePath(taskOutput, pathPart);
        if (resolved == MissingValue.INSTANCE && !allowMissing) {
            throw new DataflowResolutionException(
                    "Upstream path not found for dataflow expression '" + expr + "'"
            );
        }
        return resolved;
    }

    private static Object evaluateSingleScopedMapExpression(
            String expr,
            Map<String, Object> sourceMap,
            Pattern pattern,
            String label,
            boolean allowMissing,
            int[] exprCount
    ) {
        if (++exprCount[0] > MAX_EXPRESSIONS_PER_TASK) {
            throw new DataflowResolutionException(
                    "Task exceeded maximum dataflow expression limit of " + MAX_EXPRESSIONS_PER_TASK
            );
        }
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new DataflowResolutionException(
                    "Dataflow expression exceeds maximum length of " + MAX_EXPRESSION_LENGTH
            );
        }
        Matcher m = pattern.matcher(expr);
        if (!m.matches()) {
            throw new DataflowResolutionException("Malformed " + label + " expression '" + expr + "'");
        }
        String pathPart = m.group(1);
        if (sourceMap == null || sourceMap.isEmpty()) {
            if (allowMissing) {
                return MissingValue.INSTANCE;
            }
            throw new DataflowResolutionException(
                    "Execution " + label + " is empty for expression '" + expr + "'"
            );
        }
        Object resolved = navigatePath(sourceMap, pathPart);
        if (resolved == MissingValue.INSTANCE && !allowMissing) {
            throw new DataflowResolutionException(
                    "Execution " + label + " path not found for expression '" + expr + "'"
            );
        }
        return resolved;
    }
}
