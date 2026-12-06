package com.orynx.orchestrator.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.dag.DagValidator;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Applies declarative {@code config.memoryWrites} specs after a task completes.
 * <p>
 * Derives tenant {@code userId} strictly from the persisted {@link Workflow},
 * reuses existing memory validation/secret-scanning/bounds, is idempotent on
 * Kafka redelivery ({@code expectedVersion = null}), and keeps failures non-fatal
 * to task completion and Kafka consumption while recording bounded timeline outcomes.
 */
@Service
@Slf4j
public class TaskMemoryWriteBackService {

    private final OrganizationalMemoryService organizationalMemoryService;
    private final MemoryServiceClient memoryServiceClient;
    private final WorkflowEventRecorder workflowEventRecorder;
    private final WorkflowExecutionTaskRepository workflowExecutionTaskRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public TaskMemoryWriteBackService(
            OrganizationalMemoryService organizationalMemoryService,
            @Autowired(required = false) MemoryServiceClient memoryServiceClient,
            @Autowired(required = false) WorkflowEventRecorder workflowEventRecorder,
            @Autowired(required = false) WorkflowExecutionTaskRepository workflowExecutionTaskRepository
    ) {
        this.organizationalMemoryService = organizationalMemoryService;
        this.memoryServiceClient = memoryServiceClient;
        this.workflowEventRecorder = workflowEventRecorder;
        this.workflowExecutionTaskRepository = workflowExecutionTaskRepository;
    }

    public void applyWriteBacks(
            Workflow workflow,
            WorkflowExecution execution,
            WorkflowTask task,
            TaskCompletedEvent event
    ) {
        if (workflow == null || workflow.getUserId() == null || workflow.getUserId() <= 0
                || execution == null || execution.getId() == null
                || task == null || event == null || !event.isSuccess()) {
            return;
        }

        Long userId = workflow.getUserId();
        String taskKey = task.getTaskKey();
        String persistedConfigJson = task.getConfigJson();
        String persistedAgentKey = trimToNull(task.getAgentKey());

        if (workflowExecutionTaskRepository != null && taskKey != null && !taskKey.isBlank()) {
            Optional<WorkflowExecutionTask> execTaskOpt = workflowExecutionTaskRepository
                    .findByExecutionIdAndTaskKey(execution.getId(), taskKey);
            if (execTaskOpt.isPresent()) {
                WorkflowExecutionTask execTask = execTaskOpt.get();
                if (execTask.getConfigJson() != null && !execTask.getConfigJson().isBlank()) {
                    persistedConfigJson = execTask.getConfigJson();
                }
                String execAgentKey = trimToNull(execTask.getAgentKey());
                if (execAgentKey != null) {
                    persistedAgentKey = execAgentKey;
                }
            }
        }

        if (persistedConfigJson == null || persistedConfigJson.isBlank()) {
            return;
        }

        List<Map<String, Object>> writeSpecs = extractWriteSpecs(persistedConfigJson);
        if (writeSpecs.isEmpty()) {
            return;
        }

        JsonNode outputRoot = parseOutputJson(event.getOutputJson());

        int count = Math.min(writeSpecs.size(), DagValidator.MAX_MEMORY_WRITES_PER_TASK);
        for (int idx = 0; idx < count; idx++) {
            Map<String, Object> spec = writeSpecs.get(idx);
            String scopeStr = stringVal(spec.get("scope"));
            String memoryKey = stringVal(spec.get("memoryKey"));
            String sourcePath = stringVal(spec.get("sourcePath"));

            try {
                if (scopeStr == null || memoryKey == null || sourcePath == null) {
                    recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                            "MEMORY_WRITE_FAILED", "FAILURE", scopeStr, memoryKey, sourcePath,
                            "Memory write-back skipped: invalid memoryWrites specification");
                    continue;
                }

                String normalizedScope = scopeStr.toUpperCase(Locale.ROOT);
                if ("ORG".equals(normalizedScope)) {
                    recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                            "MEMORY_WRITE_FAILED", "FAILURE", normalizedScope, memoryKey, sourcePath,
                            "Memory write-back rejected: ORG scope writes are disallowed");
                    continue;
                }

                MemoryScope scope = MemoryScope.valueOf(normalizedScope);
                String scopeKey = resolveScopeKey(scope, workflow.getId(), execution.getId(), persistedAgentKey);
                if (scopeKey == null) {
                    recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                            "MEMORY_WRITE_FAILED", "FAILURE", normalizedScope, memoryKey, sourcePath,
                            "Memory write-back failed: missing scopeKey for " + normalizedScope);
                    continue;
                }

                JsonNode extractedNode = extractByPath(outputRoot, sourcePath);
                if (extractedNode == null || extractedNode.isMissingNode() || extractedNode.isNull()) {
                    recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                            "MEMORY_WRITE_SKIPPED", "INFO", normalizedScope, memoryKey, sourcePath,
                            "Memory write-back skipped: sourcePath '" + sourcePath + "' not present in task output");
                    continue;
                }

                Object value = objectMapper.convertValue(extractedNode, Object.class);
                Long ttlSeconds = spec.get("ttlSeconds") instanceof Number n ? n.longValue() : null;
                List<String> tags = extractTags(spec.get("tags"));

                UpsertMemoryRequest upsertReq = UpsertMemoryRequest.builder()
                        .scope(scope)
                        .scopeKey(scopeKey)
                        .memoryKey(memoryKey)
                        .value(value)
                        .tags(tags)
                        .sourceAgentKey(persistedAgentKey)
                        .sourceExecutionId(execution.getId())
                        .ttlSeconds(ttlSeconds)
                        .expectedVersion(null)
                        .build();

                if (memoryServiceClient != null && memoryServiceClient.isEnabled()) {
                    memoryServiceClient.upsertInternal(userId, upsertReq);
                } else {
                    organizationalMemoryService.upsertForUser(userId, upsertReq);
                }

                recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                        "MEMORY_WRITE_APPLIED", "SUCCESS", normalizedScope, memoryKey, sourcePath,
                        "Persisted " + normalizedScope + " memory key '" + memoryKey + "' from task output");
            } catch (Exception ex) {
                log.warn("Non-fatal memory write-back failure for workflowId={}, executionId={}, taskKey={}, memoryKey={}: {}",
                        workflow.getId(), execution.getId(), taskKey, memoryKey, ex.getMessage());
                recordTimeline(workflow.getId(), execution.getId(), task, event, idx,
                        "MEMORY_WRITE_FAILED", "FAILURE", scopeStr, memoryKey, sourcePath,
                        "Memory write-back failed: " + sanitizeErrorMessage(ex.getMessage()));
            }
        }
    }

    private List<Map<String, Object>> extractWriteSpecs(String configJson) {
        try {
            Map<String, Object> config = objectMapper.readValue(configJson, new TypeReference<>() {});
            Object raw = config != null ? config.get("memoryWrites") : null;
            if (!(raw instanceof List<?> list) || list.isEmpty()) {
                return List.of();
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> rawMap) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    rawMap.forEach((k, v) -> {
                        if (k != null) {
                            copy.put(k.toString(), v);
                        }
                    });
                    result.add(copy);
                }
            }
            return result;
        } catch (Exception ex) {
            log.warn("Failed to parse task configJson for memoryWrites: {}", ex.getMessage());
            return List.of();
        }
    }

    private JsonNode parseOutputJson(String outputJson) {
        if (outputJson == null || outputJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(outputJson);
        } catch (Exception ex) {
            return null;
        }
    }

    private static JsonNode extractByPath(JsonNode root, String sourcePath) {
        if (root == null || root.isMissingNode() || root.isNull() || sourcePath == null) {
            return null;
        }
        if ("output".equals(sourcePath)) {
            return root;
        }
        if (!sourcePath.startsWith("output.")) {
            return null;
        }
        String[] parts = sourcePath.substring("output.".length()).split("\\.");
        JsonNode current = root;
        for (String part : parts) {
            if (current == null || !current.isObject()) {
                return null;
            }
            current = current.get(part);
        }
        return current;
    }

    private static String resolveScopeKey(
            MemoryScope scope,
            Long workflowId,
            Long executionId,
            String persistedAgentKey
    ) {
        return switch (scope) {
            case EXECUTION -> String.valueOf(executionId);
            case WORKFLOW -> String.valueOf(workflowId);
            case AGENT -> persistedAgentKey;
            case ORG -> null;
        };
    }

    private static List<String> extractTags(Object rawTags) {
        if (!(rawTags instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        List<String> tags = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                tags.add(s.trim());
            }
        }
        return tags.isEmpty() ? null : tags;
    }

    private void recordTimeline(
            Long workflowId,
            Long executionId,
            WorkflowTask task,
            TaskCompletedEvent event,
            int writeIndex,
            String eventType,
            String outcome,
            String scope,
            String memoryKey,
            String sourcePath,
            String message
    ) {
        if (workflowEventRecorder == null) {
            return;
        }
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            if (scope != null) {
                metadata.put("scope", scope);
            }
            if (memoryKey != null) {
                metadata.put("memoryKey", memoryKey);
            }
            if (sourcePath != null) {
                metadata.put("sourcePath", sourcePath);
            }
            String taskKey = task.getTaskKey() != null ? task.getTaskKey() : "task-" + task.getId();
            String deterministicEventId = "mem-write:" + executionId + ":" + event.getGeneration()
                    + ":" + taskKey + ":" + writeIndex;

            workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(workflowId)
                    .taskId(task.getId())
                    .executionId(executionId)
                    .taskName(task.getName())
                    .generation(event.getGeneration())
                    .eventId(deterministicEventId)
                    .eventType(eventType)
                    .eventCategory("MEMORY")
                    .sourceService("orchestrator-service")
                    .actorType(task.getAgentKey() != null && !task.getAgentKey().isBlank() ? "AGENT" : "SYSTEM")
                    .outcome(outcome)
                    .message(message)
                    .metadata(metadata)
                    .build());
        } catch (Exception ex) {
            log.warn("Failed to record memory write-back timeline event for workflowId={}: {}",
                    workflowId, ex.getMessage());
        }
    }

    private static String stringVal(Object raw) {
        if (raw instanceof String s) {
            String trimmed = s.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
        return null;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeErrorMessage(String msg) {
        if (msg == null || msg.isBlank()) {
            return "unknown error";
        }
        String redacted = ObservabilitySanitizer.redactSensitiveText(msg);
        return redacted.length() > 200 ? redacted.substring(0, 200) : redacted;
    }
}
