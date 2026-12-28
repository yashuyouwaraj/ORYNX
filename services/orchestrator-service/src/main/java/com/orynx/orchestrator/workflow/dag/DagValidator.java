package com.orynx.orchestrator.workflow.dag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Deterministic, bounded Directed Acyclic Graph (DAG) validator using Kahn's algorithm.
 * Enforces cycle freedom, key uniqueness, dependency existence, depth/node/edge bounds,
 * and backward-compatible linear-to-DAG normalization when explicit dependencies are omitted.
 */
@Component
public class DagValidator {

    public static final int MAX_NODES = 100;
    public static final int MAX_EDGES = 500;
    public static final int MAX_DEPTH = 32;
    public static final long MIN_TIMEOUT_MS = 100L;
    public static final long MAX_TIMEOUT_MS = 300_000L;
    public static final long DEFAULT_TIMEOUT_MS = 30_000L;
    public static final int MAX_RETRIES_LIMIT = 10;
    public static final int DEFAULT_MAX_RETRIES = 2;
    public static final int MAX_CONFIG_BYTES = 16_384;
    public static final int MAX_TOTAL_WORKFLOW_CONFIG_BYTES = 262_144;
    public static final int MAX_CONFIG_NESTING_DEPTH = 8;
    public static final int MAX_CONFIG_KEYS = 64;
    public static final int MAX_EXPRESSION_LENGTH = 256;
    public static final int MAX_PATH_SEGMENTS = 8;
    public static final int MAX_ARRAY_INDEX = 9_999;
    public static final int MAX_EXPRESSIONS_PER_TASK_CONFIG = 64;
    public static final int MAX_CONDITION_DEPTH = 3;
    public static final int MAX_CONDITION_PREDICATES = 16;
    public static final int MAX_IN_LIST_SIZE = 128;
    public static final long MAX_RETRY_BACKOFF_MS = 60_000L;
    public static final double MIN_RETRY_MULTIPLIER = 1.0;
    public static final double MAX_RETRY_MULTIPLIER = 10.0;

    public static final Set<String> ALLOWED_TASK_TYPES = Set.of(
            "NOOP", "ECHO", "TRANSFORM", "SIMULATED", "HTTP_CALL", "GOOGLE_CONNECTOR", "HUMAN_WAIT",
            "IF_ELSE", "SWITCH", "MERGE", "LOOP", "WAIT", "CALL_WORKFLOW", "DATA_MAP", "CSV_PARSE", "HTML_EXTRACT",
            "AGENT_EXECUTION"
    );
    public static final String DEFAULT_PRIORITY = "NORMAL";
    public static final Set<String> ALLOWED_PRIORITIES = Set.of("LOW", "NORMAL", "HIGH", "CRITICAL");
    public static final Set<String> ALLOWED_HUMAN_WAIT_TYPES = Set.of("APPROVAL", "SIGNAL");
    public static final Set<String> ALLOWED_HUMAN_WAIT_CONFIG_KEYS = Set.of(
            "waitType", "prompt", "expectedSignalName", "timeoutSeconds", "capabilityKey", "capabilityVersion", "memoryWrites"
    );
    public static final int MAX_MEMORY_WRITES_PER_TASK = 8;
    public static final Set<String> ALLOWED_MEMORY_WRITE_SCOPES = Set.of("EXECUTION", "WORKFLOW", "AGENT");
    public static final Set<String> ALLOWED_MEMORY_WRITE_KEYS = Set.of(
            "scope", "memoryKey", "sourcePath", "ttlSeconds", "tags"
    );
    private static final Pattern MEMORY_WRITE_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern MEMORY_WRITE_TAG_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern MEMORY_WRITE_SOURCE_PATH_PATTERN = Pattern.compile("^output(\\.[A-Za-z0-9_-]{1,64}){0,8}$");
    private static final Pattern HUMAN_WAIT_SIGNAL_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");
    private static final long MIN_HUMAN_WAIT_TIMEOUT_SECONDS = 10L;
    private static final long MAX_HUMAN_WAIT_TIMEOUT_SECONDS = 30L * 24L * 3600L;
    public static final Set<String> ALLOWED_HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    public static final Set<String> ALLOWED_JOIN_POLICIES = Set.of("ALL_SUCCESS", "ANY_SUCCESS");
    public static final Set<String> ALLOWED_RETRY_POLICY_KEYS = Set.of(
            "initialBackoffMs", "maxBackoffMs", "backoffMultiplier", "jitter"
    );
    public static final Set<String> ALLOWED_CONDITION_OPERATORS = Set.of(
            "EQ", "NEQ", "GT", "GTE", "LT", "LTE", "CONTAINS", "IN", "EXISTS", "NOT_EXISTS"
    );
    private static final Pattern VALID_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern SECRET_REF_PATTERN = Pattern.compile("\\{\\{secret:([A-Za-z0-9._-]{1,64})\\}\\}");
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
    private static final ObjectMapper CONFIG_SIZE_MAPPER = new ObjectMapper();

    private static final Pattern AGENT_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");

    public record ValidatedTaskSpec(
            String taskKey,
            String name,
            String taskType,
            List<String> dependsOn,
            Map<String, Object> config,
            Map<String, Object> when,
            String joinPolicy,
            long timeoutMs,
            int maxRetries,
            Map<String, Object> retryPolicy,
            int executionOrder,
            int depth,
            String agentKey,
            String priority
    ) {
        public ValidatedTaskSpec(
                String taskKey,
                String name,
                String taskType,
                List<String> dependsOn,
                Map<String, Object> config,
                Map<String, Object> when,
                String joinPolicy,
                long timeoutMs,
                int maxRetries,
                Map<String, Object> retryPolicy,
                int executionOrder,
                int depth
        ) {
            this(taskKey, name, taskType, dependsOn, config, when, joinPolicy, timeoutMs, maxRetries, retryPolicy, executionOrder, depth, null, DEFAULT_PRIORITY);
        }

        public ValidatedTaskSpec(
                String taskKey,
                String name,
                String taskType,
                List<String> dependsOn,
                Map<String, Object> config,
                Map<String, Object> when,
                String joinPolicy,
                long timeoutMs,
                int maxRetries,
                Map<String, Object> retryPolicy,
                int executionOrder,
                int depth,
                String agentKey
        ) {
            this(taskKey, name, taskType, dependsOn, config, when, joinPolicy, timeoutMs, maxRetries, retryPolicy, executionOrder, depth, agentKey, DEFAULT_PRIORITY);
        }
    }

    public record ValidatedDag(
            List<ValidatedTaskSpec> topologicalTasks,
            int edgeCount,
            int maxDepth
    ) {}

    public ValidatedDag validateAndNormalize(List<CreateWorkflowTaskRequest> rawTasks) {
        if (rawTasks == null || rawTasks.isEmpty()) {
            throw new IllegalArgumentException("Workflow DAG must contain at least one task");
        }
        if (rawTasks.size() > MAX_NODES) {
            throw new IllegalArgumentException("Workflow DAG exceeds maximum node limit of " + MAX_NODES);
        }

        // Determine whether the caller provided any explicit dependency declarations
        boolean hasExplicitDagEdges = rawTasks.stream()
                .anyMatch(t -> t != null && t.getDependsOn() != null);

        List<CreateWorkflowTaskRequest> orderedInput = new ArrayList<>(rawTasks);
        if (!hasExplicitDagEdges) {
            // Preserve legacy executionOrder sorting when no explicit DAG edges were specified
            boolean hasOrder = orderedInput.stream().anyMatch(t -> t != null && t.getExecutionOrder() != null);
            if (hasOrder) {
                orderedInput.sort(Comparator.comparingInt(
                        t -> t.getExecutionOrder() != null ? t.getExecutionOrder() : Integer.MAX_VALUE
                ));
            }
        }

        Map<String, CreateWorkflowTaskRequest> byKey = new LinkedHashMap<>();
        List<String> normalizedKeys = new ArrayList<>(orderedInput.size());
        int totalConfigBytes = 0;

        for (int i = 0; i < orderedInput.size(); i++) {
            CreateWorkflowTaskRequest req = orderedInput.get(i);
            if (req == null) {
                throw new IllegalArgumentException("Workflow task entry at index " + i + " must not be null");
            }
            if (req.getName() == null || req.getName().isBlank()) {
                throw new IllegalArgumentException("Workflow task at index " + i + " must have a non-blank name");
            }

            String key = (req.getTaskKey() != null && !req.getTaskKey().isBlank())
                    ? req.getTaskKey().trim()
                    : "task-" + (i + 1);

            if (!VALID_KEY_PATTERN.matcher(key).matches()) {
                throw new IllegalArgumentException("Invalid taskKey '" + key + "': must match ^[A-Za-z0-9._-]{1,64}$");
            }
            if (byKey.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate taskKey detected in workflow DAG: '" + key + "'");
            }

            String taskType = normalizeTaskType(req.getTaskType());
            validateBounds(key, req);
            if ("HTTP_CALL".equals(taskType)) {
                validateHttpCallConfig(key, req.getConfig());
            } else {
                // Secret placeholder syntax (valid or malformed) is strictly restricted to HTTP_CALL tasks
                if (containsSecretPlaceholderSyntax(req.getConfig())) {
                    throw new IllegalArgumentException(
                            "Task '" + key + "' of type " + taskType + " must not reference secrets; only HTTP_CALL tasks may resolve secrets"
                    );
                }
                if ("HUMAN_WAIT".equals(taskType)) {
                    validateHumanWaitConfig(key, req.getConfig());
                }                 else if ("IF_ELSE".equals(taskType) || "SWITCH".equals(taskType) || "MERGE".equals(taskType)
                        || "LOOP".equals(taskType) || "WAIT".equals(taskType) || "CALL_WORKFLOW".equals(taskType)
                        || "GOOGLE_CONNECTOR".equals(taskType) || "DATA_MAP".equals(taskType)
                        || "CSV_PARSE".equals(taskType) || "HTML_EXTRACT".equals(taskType)) {
                    validatePhase3TaskConfig(key, taskType, req.getConfig());
                }
            }
            validateMemoryWritesConfig(key, req.getAgentKey(), req.getConfig());
            totalConfigBytes += validateConfigPayload(key, req.getConfig());
            if (totalConfigBytes > MAX_TOTAL_WORKFLOW_CONFIG_BYTES) {
                throw new IllegalArgumentException(
                        "Workflow DAG total config payload exceeds maximum limit of " + MAX_TOTAL_WORKFLOW_CONFIG_BYTES + " bytes"
                );
            }

            byKey.put(key, req);
            normalizedKeys.add(key);
        }

        // Build adjacency list and in-degree map
        Map<String, List<String>> depsByTask = new LinkedHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();

        for (String key : normalizedKeys) {
            dependents.put(key, new ArrayList<>());
            inDegree.put(key, 0);
        }

        int totalEdges = 0;
        for (int i = 0; i < normalizedKeys.size(); i++) {
            String key = normalizedKeys.get(i);
            CreateWorkflowTaskRequest req = byKey.get(key);
            List<String> deps;

            if (hasExplicitDagEdges) {
                List<String> rawDeps = req.getDependsOn() != null ? req.getDependsOn() : List.of();
                Set<String> deduped = new LinkedHashSet<>();
                for (String rawDep : rawDeps) {
                    if (rawDep == null || rawDep.isBlank()) {
                        throw new IllegalArgumentException("Task '" + key + "' contains a blank dependency key");
                    }
                    String dep = rawDep.trim();
                    if (dep.equals(key)) {
                        throw new IllegalArgumentException("Self-dependency detected on task '" + key + "'");
                    }
                    if (!byKey.containsKey(dep)) {
                        throw new IllegalArgumentException("Task '" + key + "' depends on nonexistent taskKey '" + dep + "'");
                    }
                    deduped.add(dep);
                }
                deps = List.copyOf(deduped);
            } else {
                // Legacy linear chain mapping: task[i] depends on task[i - 1]
                deps = (i == 0) ? List.of() : List.of(normalizedKeys.get(i - 1));
            }

            totalEdges += deps.size();
            if (totalEdges > MAX_EDGES) {
                throw new IllegalArgumentException("Workflow DAG exceeds maximum dependency edge limit of " + MAX_EDGES);
            }

            depsByTask.put(key, deps);
            inDegree.put(key, deps.size());
            for (String dep : deps) {
                dependents.get(dep).add(key);
            }
        }

        // Kahn's topological sort + longest-path depth + transitive ancestor closure
        ArrayDeque<String> queue = new ArrayDeque<>();
        Map<String, Integer> depthMap = new HashMap<>();
        Map<String, Set<String>> ancestorsByTask = new HashMap<>();
        for (String key : normalizedKeys) {
            ancestorsByTask.put(key, new HashSet<>());
            if (inDegree.get(key) == 0) {
                queue.add(key);
                depthMap.put(key, 1);
            }
        }

        List<String> topoOrder = new ArrayList<>(normalizedKeys.size());
        int maxDepth = 0;

        while (!queue.isEmpty()) {
            String current = queue.poll();
            topoOrder.add(current);
            int curDepth = depthMap.getOrDefault(current, 1);
            if (curDepth > maxDepth) {
                maxDepth = curDepth;
            }
            if (curDepth > MAX_DEPTH) {
                throw new IllegalArgumentException("Workflow DAG exceeds maximum depth of " + MAX_DEPTH);
            }

            Set<String> currentAncestors = ancestorsByTask.get(current);
            for (String next : dependents.get(current)) {
                Set<String> nextAncestors = ancestorsByTask.get(next);
                nextAncestors.add(current);
                nextAncestors.addAll(currentAncestors);
                int candidateDepth = curDepth + 1;
                depthMap.merge(next, candidateDepth, Math::max);
                int remaining = inDegree.get(next) - 1;
                inDegree.put(next, remaining);
                if (remaining == 0) {
                    queue.add(next);
                }
            }
        }

        if (topoOrder.size() != normalizedKeys.size()) {
            throw new IllegalArgumentException("Cycle detected in workflow DAG: graph must be acyclic");
        }

        List<ValidatedTaskSpec> validated = new ArrayList<>(topoOrder.size());
        for (int i = 0; i < topoOrder.size(); i++) {
            String key = topoOrder.get(i);
            CreateWorkflowTaskRequest req = byKey.get(key);
            long timeoutMs = req.getTimeoutMs() != null ? req.getTimeoutMs() : DEFAULT_TIMEOUT_MS;
            int maxRetries = req.getMaxRetries() != null ? req.getMaxRetries() : DEFAULT_MAX_RETRIES;
            Map<String, Object> config = req.getConfig() != null ? Map.copyOf(req.getConfig()) : Map.of();
            String joinPolicy = normalizeJoinPolicy(key, req.getJoinPolicy());
            Set<String> allowedAncestors = ancestorsByTask.getOrDefault(key, Set.of());
            String agentKey = normalizeOptionalAgentKey(key, req.getAgentKey());

            // Validate dataflow expressions inside config against allowed upstream ancestors
            int[] exprCount = new int[]{0};
            validateDataflowReferencesInValue(key, config, allowedAncestors, exprCount);
            if (agentKey == null && containsAgentNamespaceSyntax(config)) {
                throw new IllegalArgumentException(
                        "Task '" + key + "' uses {{agent.*}} or {{agentMemory.*}} expressions and requires a non-blank agentKey"
                );
            }

            // Validate optional `when` condition block (forbids any secret syntax, enforces ancestor-only refs & bounds)
            Map<String, Object> when = null;
            if (req.getWhen() != null && !req.getWhen().isEmpty()) {
                if (containsSecretPlaceholderSyntax(req.getWhen())) {
                    throw new IllegalArgumentException(
                            "Task '" + key + "' 'when' condition must not reference secrets"
                    );
                }
                if (agentKey == null && containsAgentNamespaceSyntax(req.getWhen())) {
                    throw new IllegalArgumentException(
                            "Task '" + key + "' 'when' condition uses {{agent.*}} or {{agentMemory.*}} expressions and requires a non-blank agentKey"
                    );
                }
                int[] predicateCount = new int[]{0};
                validateWhenCondition(key, req.getWhen(), allowedAncestors, 1, predicateCount);
                when = Map.copyOf(req.getWhen());
            }

            Map<String, Object> retryPolicy = validateRetryPolicy(key, req.getRetryPolicy());
            String priority = normalizePriority(key, req.getPriority());

            validated.add(new ValidatedTaskSpec(
                    key,
                    req.getName().trim(),
                    normalizeTaskType(req.getTaskType()),
                    depsByTask.get(key),
                    config,
                    when,
                    joinPolicy,
                    timeoutMs,
                    maxRetries,
                    retryPolicy,
                    i + 1,
                    depthMap.getOrDefault(key, 1),
                    agentKey,
                    priority
            ));
        }

        return new ValidatedDag(List.copyOf(validated), totalEdges, maxDepth);
    }

    public static String normalizePriority(String taskKey, String rawPriority) {
        if (rawPriority == null || rawPriority.isBlank()) {
            return DEFAULT_PRIORITY;
        }
        String normalized = rawPriority.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_PRIORITIES.contains(normalized)) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' has unsupported priority '" + rawPriority
                            + "'; allowed values: LOW, NORMAL, HIGH, CRITICAL"
            );
        }
        return normalized;
    }

    private String normalizeOptionalAgentKey(String taskKey, String rawAgentKey) {
        if (rawAgentKey == null || rawAgentKey.isBlank()) {
            return null;
        }
        String trimmed = rawAgentKey.trim();
        if (!AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' has invalid agentKey '" + trimmed + "' (must match ^[A-Za-z0-9._-]{2,64}$)");
        }
        return trimmed;
    }

    private String normalizeTaskType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return "NOOP";
        }
        String upper = rawType.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_TASK_TYPES.contains(upper)) {
            throw new IllegalArgumentException(
                    "Unsupported taskType '" + rawType + "'. Allowed types: " + ALLOWED_TASK_TYPES
            );
        }
        return upper;
    }

    private void validatePhase3TaskConfig(String key, String taskType, Map<String, Object> config) {
        Map<String, Object> cfg = config != null ? config : Map.of();
        switch (taskType) {
            case "IF_ELSE" -> {
                if (!(cfg.get("condition") instanceof Map<?, ?> cond) || cond.isEmpty()) {
                    throw new IllegalArgumentException("IF_ELSE task '" + key + "' requires a non-empty 'condition' object");
                }
            }
            case "SWITCH" -> {
                if (!(cfg.get("cases") instanceof List<?> cases) || cases.isEmpty()) {
                    throw new IllegalArgumentException("SWITCH task '" + key + "' requires a non-empty 'cases' list");
                }
            }
            case "MERGE" -> {
                Object modeObj = cfg.get("mode");
                if (modeObj != null) {
                    String mode = String.valueOf(modeObj).trim().toUpperCase(Locale.ROOT);
                    if (!Set.of("COMBINE_OBJECTS", "COLLECT_ARRAY", "FIRST_COMPLETED").contains(mode)) {
                        throw new IllegalArgumentException("MERGE task '" + key + "' has unsupported mode '" + mode + "'");
                    }
                }
            }
            case "LOOP" -> {
                if (cfg.get("maxIterations") instanceof Number n) {
                    int maxIter = n.intValue();
                    if (maxIter < 1 || maxIter > 1000) {
                        throw new IllegalArgumentException("LOOP task '" + key + "' maxIterations must be between 1 and 1000");
                    }
                }
            }
            case "WAIT" -> {
                boolean hasDuration = cfg.get("durationSeconds") instanceof Number;
                boolean hasResumeAt = cfg.get("resumeAt") instanceof String s && !s.isBlank();
                if (!hasDuration && !hasResumeAt) {
                    throw new IllegalArgumentException("WAIT task '" + key + "' requires 'durationSeconds' or 'resumeAt'");
                }
                if (cfg.get("durationSeconds") instanceof Number num) {
                    long sec = num.longValue();
                    if (sec < MIN_HUMAN_WAIT_TIMEOUT_SECONDS || sec > MAX_HUMAN_WAIT_TIMEOUT_SECONDS) {
                        throw new IllegalArgumentException(
                                "WAIT task '" + key + "' durationSeconds must be between "
                                        + MIN_HUMAN_WAIT_TIMEOUT_SECONDS + " and " + MAX_HUMAN_WAIT_TIMEOUT_SECONDS);
                    }
                }
            }
            case "CALL_WORKFLOW" -> {
                if (!(cfg.get("targetWorkflowId") instanceof Number num) || num.longValue() <= 0) {
                    throw new IllegalArgumentException("CALL_WORKFLOW task '" + key + "' requires positive 'targetWorkflowId'");
                }
            }
            case "GOOGLE_CONNECTOR" -> {
                if (!(cfg.get("connectionId") instanceof Number num) || num.longValue() <= 0) {
                    throw new IllegalArgumentException("GOOGLE_CONNECTOR task '" + key + "' requires positive 'connectionId'");
                }
                Object rawOperation = cfg.get("operation");
                if (!(rawOperation instanceof String operation) || operation.isBlank()) {
                    throw new IllegalArgumentException("GOOGLE_CONNECTOR task '" + key + "' requires 'operation'");
                }
            }
            case "DATA_MAP" -> {
                if (!(cfg.get("mappings") instanceof List<?> mappings) || mappings.isEmpty()) {
                    throw new IllegalArgumentException("DATA_MAP task '" + key + "' requires a non-empty 'mappings' list");
                }
            }
            case "CSV_PARSE" -> {
                if (cfg.get("maxRows") instanceof Number n && (n.intValue() < 1 || n.intValue() > 5000)) {
                    throw new IllegalArgumentException("CSV_PARSE task '" + key + "' maxRows must be between 1 and 5000");
                }
            }
            case "HTML_EXTRACT" -> {
                if (!(cfg.get("selectors") instanceof List<?> selectors) || selectors.isEmpty() || selectors.size() > 32) {
                    throw new IllegalArgumentException("HTML_EXTRACT task '" + key + "' requires 1..32 'selectors'");
                }
            }
        }
    }

    private void validateHumanWaitConfig(String key, Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' requires config with waitType and prompt");
        }
        for (String field : config.keySet()) {
            if (!ALLOWED_HUMAN_WAIT_CONFIG_KEYS.contains(field)) {
                throw new IllegalArgumentException(
                        "HUMAN_WAIT task '" + key + "' contains unsupported config key '" + field + "'"
                );
            }
        }
        Object rawWaitType = config.get("waitType");
        if (!(rawWaitType instanceof String waitTypeStr) || waitTypeStr.isBlank()) {
            throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' requires waitType (APPROVAL or SIGNAL)");
        }
        String waitType = waitTypeStr.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_HUMAN_WAIT_TYPES.contains(waitType)) {
            throw new IllegalArgumentException(
                    "HUMAN_WAIT task '" + key + "' has unsupported waitType '" + waitTypeStr + "'. Allowed: " + ALLOWED_HUMAN_WAIT_TYPES
            );
        }
        Object rawPrompt = config.get("prompt");
        if (!(rawPrompt instanceof String promptStr) || promptStr.isBlank()) {
            throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' requires a non-blank prompt");
        }
        if (promptStr.trim().length() > 1000) {
            throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' prompt must not exceed 1000 characters");
        }
        Object rawSignal = config.get("expectedSignalName");
        if ("SIGNAL".equals(waitType)) {
            if (!(rawSignal instanceof String sigStr) || sigStr.isBlank()) {
                throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' requires expectedSignalName when waitType is SIGNAL");
            }
            if (!HUMAN_WAIT_SIGNAL_PATTERN.matcher(sigStr.trim()).matches()) {
                throw new IllegalArgumentException(
                        "HUMAN_WAIT task '" + key + "' expectedSignalName must match ^[A-Za-z0-9._-]{2,64}$"
                );
            }
        } else if (rawSignal != null && !String.valueOf(rawSignal).isBlank()) {
            throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' expectedSignalName is only allowed when waitType is SIGNAL");
        }
        Object rawTimeout = config.get("timeoutSeconds");
        if (rawTimeout != null) {
            if (!(rawTimeout instanceof Integer || rawTimeout instanceof Long)) {
                throw new IllegalArgumentException("HUMAN_WAIT task '" + key + "' timeoutSeconds must be an integer");
            }
            long sec = ((Number) rawTimeout).longValue();
            if (sec < MIN_HUMAN_WAIT_TIMEOUT_SECONDS || sec > MAX_HUMAN_WAIT_TIMEOUT_SECONDS) {
                throw new IllegalArgumentException(
                        "HUMAN_WAIT task '" + key + "' timeoutSeconds must be between "
                                + MIN_HUMAN_WAIT_TIMEOUT_SECONDS + " and " + MAX_HUMAN_WAIT_TIMEOUT_SECONDS
                );
            }
        }
    }

    private void validateBounds(String key, CreateWorkflowTaskRequest req) {
        if (req.getTimeoutMs() != null) {
            if (req.getTimeoutMs() < MIN_TIMEOUT_MS || req.getTimeoutMs() > MAX_TIMEOUT_MS) {
                throw new IllegalArgumentException(
                        "Task '" + key + "' timeoutMs must be between " + MIN_TIMEOUT_MS + " and " + MAX_TIMEOUT_MS
                );
            }
        }
        if (req.getMaxRetries() != null) {
            if (req.getMaxRetries() < 0 || req.getMaxRetries() > MAX_RETRIES_LIMIT) {
                throw new IllegalArgumentException(
                        "Task '" + key + "' maxRetries must be between 0 and " + MAX_RETRIES_LIMIT
                );
            }
        }
    }

    private Map<String, Object> validateRetryPolicy(String key, Map<String, Object> rawPolicy) {
        if (rawPolicy == null || rawPolicy.isEmpty()) {
            return null;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        Long initialBackoffMs = null;
        Long maxBackoffMs = null;

        for (Map.Entry<String, Object> entry : rawPolicy.entrySet()) {
            String field = entry.getKey();
            Object value = entry.getValue();
            if (!ALLOWED_RETRY_POLICY_KEYS.contains(field)) {
                throw new IllegalArgumentException(
                        "Task '" + key + "' retryPolicy contains unsupported key '" + field + "'. Allowed: " + ALLOWED_RETRY_POLICY_KEYS
                );
            }
            switch (field) {
                case "initialBackoffMs" -> {
                    long v = requireIntegralBackoff(key, field, value);
                    initialBackoffMs = v;
                    normalized.put(field, v);
                }
                case "maxBackoffMs" -> {
                    long v = requireIntegralBackoff(key, field, value);
                    maxBackoffMs = v;
                    normalized.put(field, v);
                }
                case "backoffMultiplier" -> {
                    if (!(value instanceof Number num)) {
                        throw new IllegalArgumentException("Task '" + key + "' retryPolicy.backoffMultiplier must be a number");
                    }
                    double mult = num.doubleValue();
                    if (Double.isNaN(mult) || Double.isInfinite(mult)
                            || mult < MIN_RETRY_MULTIPLIER || mult > MAX_RETRY_MULTIPLIER) {
                        throw new IllegalArgumentException(
                                "Task '" + key + "' retryPolicy.backoffMultiplier must be between "
                                        + MIN_RETRY_MULTIPLIER + " and " + MAX_RETRY_MULTIPLIER
                        );
                    }
                    normalized.put(field, mult);
                }
                case "jitter" -> {
                    if (!(value instanceof Boolean b)) {
                        throw new IllegalArgumentException("Task '" + key + "' retryPolicy.jitter must be a boolean");
                    }
                    normalized.put(field, b);
                }
                default -> throw new IllegalArgumentException("Unsupported retryPolicy key: " + field);
            }
        }

        if (initialBackoffMs != null && maxBackoffMs != null && maxBackoffMs < initialBackoffMs) {
            throw new IllegalArgumentException(
                    "Task '" + key + "' retryPolicy.maxBackoffMs (" + maxBackoffMs
                            + ") must be >= initialBackoffMs (" + initialBackoffMs + ")"
            );
        }

        return Map.copyOf(normalized);
    }

    private long requireIntegralBackoff(String taskKey, String field, Object value) {
        if (!(value instanceof Number num)) {
            throw new IllegalArgumentException("Task '" + taskKey + "' retryPolicy." + field + " must be an integer");
        }
        long ms;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            ms = num.longValue();
        } else if (value instanceof java.math.BigInteger bi) {
            try {
                ms = bi.longValueExact();
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' retryPolicy." + field + " must be between 0 and " + MAX_RETRY_BACKOFF_MS
                );
            }
        } else if (value instanceof java.math.BigDecimal bd) {
            try {
                ms = bd.longValueExact();
            } catch (ArithmeticException invalid) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' retryPolicy." + field + " must be a whole number between 0 and " + MAX_RETRY_BACKOFF_MS
                );
            }
        } else if (value instanceof Double || value instanceof Float) {
            double d = num.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || Math.floor(d) != d) {
                throw new IllegalArgumentException("Task '" + taskKey + "' retryPolicy." + field + " must be a whole number");
            }
            if (d < 0.0 || d > (double) MAX_RETRY_BACKOFF_MS) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' retryPolicy." + field + " must be between 0 and " + MAX_RETRY_BACKOFF_MS
                );
            }
            ms = (long) d;
        } else {
            throw new IllegalArgumentException("Task '" + taskKey + "' retryPolicy." + field + " must be an integer");
        }
        if (ms < 0 || ms > MAX_RETRY_BACKOFF_MS) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' retryPolicy." + field + " must be between 0 and " + MAX_RETRY_BACKOFF_MS
            );
        }
        return ms;
    }

    private int validateConfigPayload(String key, Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return 0;
        }
        if (config.size() > MAX_CONFIG_KEYS) {
            throw new IllegalArgumentException(
                    "Task '" + key + "' config exceeds maximum top-level key limit of " + MAX_CONFIG_KEYS
            );
        }
        validateNestingDepth(key, config, 1);
        try {
            byte[] serialized = CONFIG_SIZE_MAPPER.writeValueAsString(config).getBytes(StandardCharsets.UTF_8);
            if (serialized.length > MAX_CONFIG_BYTES) {
                throw new IllegalArgumentException(
                        "Task '" + key + "' config exceeds maximum serialized size of " + MAX_CONFIG_BYTES + " bytes"
                );
            }
            return serialized.length;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Task '" + key + "' config could not be serialized");
        }
    }

    private void validateNestingDepth(String key, Object value, int depth) {
        if (depth > MAX_CONFIG_NESTING_DEPTH) {
            throw new IllegalArgumentException(
                    "Task '" + key + "' config exceeds maximum nesting depth of " + MAX_CONFIG_NESTING_DEPTH
            );
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                validateNestingDepth(key, v, depth + 1);
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                validateNestingDepth(key, item, depth + 1);
            }
        }
    }

    private void validateHttpCallConfig(String key, Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            throw new IllegalArgumentException("HTTP_CALL task '" + key + "' requires a config with a valid 'url'");
        }
        Object rawUrl = config.get("url");
        if (!(rawUrl instanceof String urlStr) || urlStr.isBlank()) {
            throw new IllegalArgumentException("HTTP_CALL task '" + key + "' requires a non-blank 'url'");
        }
        if (containsSecretPlaceholderInUrl(urlStr)) {
            throw new IllegalArgumentException(
                    "HTTP_CALL task '" + key + "' URL must not contain secret placeholders"
            );
        }
        String urlForStaticCheck = urlStr.trim()
                .replaceAll("\\{\\{tasks\\.[^}]+\\}\\}", "placeholder")
                .replaceAll("\\{\\{input\\.[^}]+\\}\\}", "placeholder")
                .replaceAll("\\{\\{input\\[[^}]+\\]\\}\\}", "placeholder")
                .replaceAll("\\{\\{memory\\.[^}]+\\}\\}", "placeholder")
                .replaceAll("\\{\\{memory\\[[^}]+\\]\\}\\}", "placeholder")
                .replaceAll("\\{\\{agentMemory\\.[^}]+\\}\\}", "placeholder")
                .replaceAll("\\{\\{agentMemory\\[[^}]+\\]\\}\\}", "placeholder")
                .replaceAll("\\{\\{agent\\.[^}]+\\}\\}", "placeholder")
                .replaceAll("\\{\\{agent\\[[^}]+\\]\\}\\}", "placeholder");
        try {
            java.net.URI uri = java.net.URI.create(urlForStaticCheck);
            String scheme = uri.getScheme();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                throw new IllegalArgumentException("HTTP_CALL task '" + key + "' URL must use http or https scheme");
            }
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
                throw new IllegalArgumentException("HTTP_CALL task '" + key + "' URL must not embed credentials in userInfo");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("HTTP_CALL task '" + key + "' URL must include a valid host");
            }
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("HTTP_CALL task")) {
                throw e;
            }
            throw new IllegalArgumentException("HTTP_CALL task '" + key + "' has malformed URL");
        }

        Object rawMethod = config.get("method");
        if (rawMethod != null) {
            String method = String.valueOf(rawMethod).trim().toUpperCase(Locale.ROOT);
            if (!ALLOWED_HTTP_METHODS.contains(method)) {
                throw new IllegalArgumentException(
                        "HTTP_CALL task '" + key + "' has unsupported method '" + rawMethod + "'. Allowed: " + ALLOWED_HTTP_METHODS
                );
            }
        }
    }

    private String normalizeJoinPolicy(String key, String rawJoinPolicy) {
        if (rawJoinPolicy == null || rawJoinPolicy.isBlank()) {
            return "ALL_SUCCESS";
        }
        String upper = rawJoinPolicy.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_JOIN_POLICIES.contains(upper)) {
            throw new IllegalArgumentException(
                    "Task '" + key + "' has unsupported joinPolicy '" + rawJoinPolicy + "'. Allowed: " + ALLOWED_JOIN_POLICIES
            );
        }
        return upper;
    }

    private void validateDataflowReferencesInValue(
            String taskKey,
            Object value,
            Set<String> allowedAncestors,
            int[] exprCount
    ) {
        if (value instanceof String s) {
            validateDataflowExpressionsInString(taskKey, s, allowedAncestors, exprCount);
        } else if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                validateDataflowReferencesInValue(taskKey, v, allowedAncestors, exprCount);
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                validateDataflowReferencesInValue(taskKey, item, allowedAncestors, exprCount);
            }
        }
    }

    private void validateDataflowExpressionsInString(
            String taskKey,
            String text,
            Set<String> allowedAncestors,
            int[] exprCount
    ) {
        if (text == null || !text.contains("{{")) {
            return;
        }
        int idx = 0;
        while (idx < text.length()) {
            int open = text.indexOf("{{", idx);
            if (open < 0) {
                return;
            }
            // Escaped literal `\{{` is not an expression (odd number of preceding backslashes)
            int backslashes = 0;
            for (int p = open - 1; p >= idx && text.charAt(p) == '\\'; p--) {
                backslashes++;
            }
            if ((backslashes & 1) == 1) {
                idx = open + 2;
                continue;
            }
            int close = text.indexOf("}}", open + 2);
            if (close < 0) {
                if (text.startsWith("{{tasks", open) || text.startsWith("{{input", open)
                        || text.startsWith("{{memory", open) || text.startsWith("{{agentMemory", open)
                        || text.startsWith("{{agent", open)) {
                    throw new IllegalArgumentException("Task '" + taskKey + "' contains an unclosed dataflow expression");
                }
                if (text.startsWith("{{secret:", open)) {
                    throw new IllegalArgumentException("Task '" + taskKey + "' contains an unclosed secret placeholder");
                }
                idx = open + 2;
                continue;
            }
            String token = text.substring(open, close + 2);
            if (token.startsWith("{{secret:")) {
                if (!SECRET_REF_PATTERN.matcher(token).matches()) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' contains a malformed secret placeholder"
                    );
                }
                idx = close + 2;
                continue;
            }
            if (token.startsWith("{{tasks")) {
                validateSingleDataflowExpression(taskKey, token, allowedAncestors, exprCount);
            } else if (token.startsWith("{{input")) {
                validateSingleInputOrMemoryExpression(taskKey, token, INPUT_EXPR_PATTERN, "input", exprCount);
            } else if (token.startsWith("{{memory")) {
                validateSingleInputOrMemoryExpression(taskKey, token, MEMORY_EXPR_PATTERN, "memory", exprCount);
            } else if (token.startsWith("{{agentMemory")) {
                validateSingleInputOrMemoryExpression(taskKey, token, AGENT_MEMORY_EXPR_PATTERN, "agentMemory", exprCount);
            } else if (token.startsWith("{{agent")) {
                validateSingleInputOrMemoryExpression(taskKey, token, AGENT_EXPR_PATTERN, "agent", exprCount);
            } else {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' contains unsupported expression syntax '" + token + "'"
                );
            }
            idx = close + 2;
        }
    }

    private void validateSingleDataflowExpression(
            String taskKey,
            String expr,
            Set<String> allowedAncestors,
            int[] exprCount
    ) {
        if (++exprCount[0] > MAX_EXPRESSIONS_PER_TASK_CONFIG) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' exceeds maximum dataflow expression limit of " + MAX_EXPRESSIONS_PER_TASK_CONFIG
            );
        }
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' dataflow expression exceeds maximum length of " + MAX_EXPRESSION_LENGTH
            );
        }
        java.util.regex.Matcher m = DATAFLOW_EXPR_PATTERN.matcher(expr);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' has malformed dataflow expression '" + expr + "'"
            );
        }
        String refTaskKey = m.group(1);
        String pathPart = m.group(2);
        if (refTaskKey.equals(taskKey)) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' cannot reference its own output in dataflow expression"
            );
        }
        if (!allowedAncestors.contains(refTaskKey)) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' references non-ancestor task '" + refTaskKey + "' in dataflow expression"
            );
        }
        java.util.regex.Matcher pm = PATH_TOKEN_PATTERN.matcher(pathPart);
        int segments = 0;
        while (pm.find()) {
            segments++;
            if (segments > MAX_PATH_SEGMENTS) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' dataflow path exceeds maximum depth of " + MAX_PATH_SEGMENTS
                );
            }
            if (pm.group(2) != null) {
                int arrIdx = Integer.parseInt(pm.group(2));
                if (arrIdx < 0 || arrIdx > MAX_ARRAY_INDEX) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' dataflow array index out of bounds: " + arrIdx
                    );
                }
            }
        }
    }

    private void validateSingleInputOrMemoryExpression(
            String taskKey,
            String expr,
            Pattern exprPattern,
            String label,
            int[] exprCount
    ) {
        if (++exprCount[0] > MAX_EXPRESSIONS_PER_TASK_CONFIG) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' exceeds maximum dataflow expression limit of " + MAX_EXPRESSIONS_PER_TASK_CONFIG
            );
        }
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' dataflow expression exceeds maximum length of " + MAX_EXPRESSION_LENGTH
            );
        }
        java.util.regex.Matcher m = exprPattern.matcher(expr);
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' has malformed " + label + " expression '" + expr + "'"
            );
        }
        String pathPart = m.group(1);
        java.util.regex.Matcher pm = PATH_TOKEN_PATTERN.matcher(pathPart);
        int segments = 0;
        while (pm.find()) {
            segments++;
            if (segments > MAX_PATH_SEGMENTS) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' " + label + " path exceeds maximum depth of " + MAX_PATH_SEGMENTS
                );
            }
            if (pm.group(2) != null) {
                int arrIdx = Integer.parseInt(pm.group(2));
                if (arrIdx < 0 || arrIdx > MAX_ARRAY_INDEX) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' " + label + " array index out of bounds: " + arrIdx
                    );
                }
            }
        }
    }

    private void validateWhenCondition(
            String taskKey,
            Map<String, Object> cond,
            Set<String> allowedAncestors,
            int depth,
            int[] predicateCount
    ) {
        if (depth > MAX_CONDITION_DEPTH) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' 'when' condition exceeds maximum nesting depth of " + MAX_CONDITION_DEPTH
            );
        }
        boolean hasAll = cond.containsKey("all");
        boolean hasAny = cond.containsKey("any");
        boolean hasOp = cond.containsKey("operator");

        int forms = (hasAll ? 1 : 0) + (hasAny ? 1 : 0) + (hasOp ? 1 : 0);
        if (forms != 1) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' 'when' condition must specify exactly one of 'all', 'any', or leaf 'operator'"
            );
        }

        if (hasAll || hasAny) {
            Object rawList = hasAll ? cond.get("all") : cond.get("any");
            if (!(rawList instanceof List<?> children) || children.isEmpty()) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' 'when' combinator must contain a non-empty list of conditions"
                );
            }
            for (Object child : children) {
                if (!(child instanceof Map<?, ?> rawChild)) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' 'when' combinator entry must be a condition object"
                    );
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> childMap = (Map<String, Object>) rawChild;
                validateWhenCondition(taskKey, childMap, allowedAncestors, depth + 1, predicateCount);
            }
            return;
        }

        if (++predicateCount[0] > MAX_CONDITION_PREDICATES) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' 'when' condition exceeds maximum predicate count of " + MAX_CONDITION_PREDICATES
            );
        }

        Object rawOp = cond.get("operator");
        if (!(rawOp instanceof String opStr) || opStr.isBlank()) {
            throw new IllegalArgumentException("Task '" + taskKey + "' 'when' predicate requires a non-blank 'operator'");
        }
        String op = opStr.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_CONDITION_OPERATORS.contains(op)) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' 'when' has unsupported operator '" + rawOp + "'. Allowed: " + ALLOWED_CONDITION_OPERATORS
            );
        }
        if (!cond.containsKey("left")) {
            throw new IllegalArgumentException("Task '" + taskKey + "' 'when' predicate requires 'left' operand");
        }
        boolean unary = "EXISTS".equals(op) || "NOT_EXISTS".equals(op);
        if (unary && cond.containsKey("right")) {
            throw new IllegalArgumentException("Task '" + taskKey + "' 'when' unary operator '" + op + "' must not specify 'right'");
        }
        if (!unary && !cond.containsKey("right")) {
            throw new IllegalArgumentException("Task '" + taskKey + "' 'when' operator '" + op + "' requires 'right' operand");
        }
        if ("IN".equals(op)) {
            Object right = cond.get("right");
            if (right instanceof List<?> list && list.size() > MAX_IN_LIST_SIZE) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' 'when' IN list exceeds maximum size of " + MAX_IN_LIST_SIZE
                );
            }
        }
        int[] condExprCount = new int[]{0};
        validateDataflowReferencesInValue(taskKey, cond.get("left"), allowedAncestors, condExprCount);
        if (!unary) {
            validateDataflowReferencesInValue(taskKey, cond.get("right"), allowedAncestors, condExprCount);
        }
    }

    private static boolean containsAgentNamespaceSyntax(Object value) {
        if (value instanceof String s) {
            return s.contains("{{agent.") || s.contains("{{agent[")
                    || s.contains("{{agentMemory.") || s.contains("{{agentMemory[");
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                if (containsAgentNamespaceSyntax(v)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (containsAgentNamespaceSyntax(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsSecretPlaceholderSyntax(Object value) {
        if (value instanceof String s) {
            return s.contains("{{secret:");
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                if (containsSecretPlaceholderSyntax(v)) {
                    return true;
                }
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                if (containsSecretPlaceholderSyntax(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsSecretPlaceholderInUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return false;
        }
        String candidate = rawUrl;
        for (int pass = 0; pass <= 2; pass++) {
            String lower = candidate.toLowerCase(Locale.ROOT);
            if (lower.contains("{{secret:") || lower.contains("{{secret%3a")) {
                return true;
            }
            if (!candidate.contains("%")) {
                break;
            }
            try {
                String decoded = java.net.URLDecoder.decode(
                        candidate.replace("+", "%2B"),
                        StandardCharsets.UTF_8
                );
                if (decoded.equals(candidate)) {
                    break;
                }
                candidate = decoded;
            } catch (IllegalArgumentException ignored) {
                break;
            }
        }
        return false;
    }

    private void validateMemoryWritesConfig(String taskKey, String agentKey, Map<String, Object> config) {
        if (config == null || !config.containsKey("memoryWrites")) {
            return;
        }
        Object rawWrites = config.get("memoryWrites");
        if (rawWrites == null) {
            return;
        }
        if (!(rawWrites instanceof List<?> writes)) {
            throw new IllegalArgumentException("Task '" + taskKey + "' 'memoryWrites' must be an array");
        }
        if (writes.size() > MAX_MEMORY_WRITES_PER_TASK) {
            throw new IllegalArgumentException(
                    "Task '" + taskKey + "' 'memoryWrites' exceeds maximum limit of " + MAX_MEMORY_WRITES_PER_TASK
            );
        }
        for (int i = 0; i < writes.size(); i++) {
            Object item = writes.get(i);
            if (!(item instanceof Map<?, ?> spec)) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "] must be an object"
                );
            }
            for (Object k : spec.keySet()) {
                String keyName = k != null ? k.toString() : "";
                if (!ALLOWED_MEMORY_WRITE_KEYS.contains(keyName)) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' memoryWrites[" + i + "] contains unsupported key '" + keyName + "'"
                    );
                }
            }

            Object rawScope = spec.get("scope");
            if (!(rawScope instanceof String scopeStr) || scopeStr.isBlank()) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "].scope is required"
                );
            }
            String normalizedScope = scopeStr.trim().toUpperCase(Locale.ROOT);
            if ("ORG".equals(normalizedScope)) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "].scope cannot be 'ORG'; only EXECUTION, WORKFLOW, or AGENT are allowed"
                );
            }
            if (!ALLOWED_MEMORY_WRITE_SCOPES.contains(normalizedScope)) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "].scope '" + scopeStr + "' must be one of EXECUTION, WORKFLOW, AGENT"
                );
            }
            if ("AGENT".equals(normalizedScope) && (agentKey == null || agentKey.isBlank())) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "] uses AGENT scope but task has no agentKey"
                );
            }

            Object rawMemKey = spec.get("memoryKey");
            if (!(rawMemKey instanceof String memKey) || !MEMORY_WRITE_KEY_PATTERN.matcher(memKey.trim()).matches()) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "].memoryKey must match ^[A-Za-z0-9._-]{1,128}$"
                );
            }

            Object rawSourcePath = spec.get("sourcePath");
            if (!(rawSourcePath instanceof String sourcePath) || !MEMORY_WRITE_SOURCE_PATH_PATTERN.matcher(sourcePath.trim()).matches()) {
                throw new IllegalArgumentException(
                        "Task '" + taskKey + "' memoryWrites[" + i + "].sourcePath must match ^output(\\.[A-Za-z0-9_-]{1,64}){0,8}$"
                );
            }

            Object rawTtl = spec.get("ttlSeconds");
            if (rawTtl != null) {
                if (!(rawTtl instanceof Number ttlNum) || ttlNum instanceof Double || ttlNum instanceof Float) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' memoryWrites[" + i + "].ttlSeconds must be an integer"
                    );
                }
                long ttl = ttlNum.longValue();
                if (ttl < 1L || ttl > 31_536_000L) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' memoryWrites[" + i + "].ttlSeconds must be between 1 and 31536000"
                    );
                }
            }

            Object rawTags = spec.get("tags");
            if (rawTags != null) {
                if (!(rawTags instanceof List<?> tagList)) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' memoryWrites[" + i + "].tags must be an array"
                    );
                }
                if (tagList.size() > 16) {
                    throw new IllegalArgumentException(
                            "Task '" + taskKey + "' memoryWrites[" + i + "].tags exceeds maximum of 16 tags"
                    );
                }
                for (Object t : tagList) {
                    if (!(t instanceof String tagStr) || !MEMORY_WRITE_TAG_PATTERN.matcher(tagStr.trim()).matches()) {
                        throw new IllegalArgumentException(
                                "Task '" + taskKey + "' memoryWrites[" + i + "].tags entries must match ^[A-Za-z0-9._-]{1,64}$"
                        );
                    }
                }
            }
        }
    }

    public static Set<String> extractSecretReferences(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return Set.of();
        }
        Set<String> refs = new LinkedHashSet<>();
        collectSecretRefs(config, refs);
        return refs;
    }

    private static void collectSecretRefs(Object value, Set<String> refs) {
        if (value instanceof String s && s.contains("{{secret:")) {
            java.util.regex.Matcher m = SECRET_REF_PATTERN.matcher(s);
            while (m.find()) {
                refs.add(m.group(1));
            }
        } else if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                collectSecretRefs(v, refs);
            }
        } else if (value instanceof Collection<?> col) {
            for (Object item : col) {
                collectSecretRefs(item, refs);
            }
        }
    }
}
