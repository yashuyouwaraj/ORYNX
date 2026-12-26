package com.orynx.orchestrator.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.memory.dto.MemoryEntryResponse;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.memory.dto.UpsertMemoryResult;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import jakarta.persistence.OptimisticLockException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
public class OrganizationalMemoryService {

    public static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    public static final Pattern TAG_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern SECRET_REF_PATTERN = Pattern.compile("\\{\\{secret:[^}]*\\}\\}", Pattern.CASE_INSENSITIVE);
    private static final Pattern PEM_KEY_PATTERN = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    private static final Pattern JWT_PATTERN = Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    private static final Pattern STANDALONE_AUTH_PATTERN = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9\\-._~+/]{6,}={0,2}(\\s|$|[,;\"'&\\]})])"
    );
    private static final Pattern URL_CREDENTIAL_PATTERN = Pattern.compile("://[^\\s:/@]+:[^\\s@]+@");
    private static final int MAX_VALUE_BYTES = 16_384;
    private static final int MAX_NESTING_DEPTH = 6;
    private static final int MAX_TAGS = 16;
    private static final int MAX_PAGE_SIZE = 100;
    private static final long MAX_TTL_SECONDS = 31_536_000L;
    private static final int MAX_SNAPSHOT_ENTRIES = 64;
    private static final int MAX_SNAPSHOT_BYTES = 32_768;

    private static final Set<String> FORBIDDEN_VALUE_KEY_TOKENS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "jwt", "authorization",
            "apikey", "accesskey", "credential", "privatekey", "bearer", "clientsecret"
    );

    private final OrganizationalMemoryRepository memoryRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final AgentRepository agentRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public OrganizationalMemoryService(
            OrganizationalMemoryRepository memoryRepository,
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            AgentRepository agentRepository
    ) {
        this.memoryRepository = memoryRepository;
        this.workflowRepository = workflowRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.agentRepository = agentRepository;
    }

    @Transactional
    public UpsertMemoryResult upsert(UpsertMemoryRequest request) {
        return doUpsert(requireCurrentUserId(), request);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UpsertMemoryResult upsertForUser(Long userId, UpsertMemoryRequest request) {
        return doUpsert(userId, request);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public UpsertMemoryResult upsertForUserInTx(Long userId, UpsertMemoryRequest request) {
        return doUpsert(userId, request);
    }

    private UpsertMemoryResult doUpsert(Long userId, UpsertMemoryRequest request) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid userId is required for organizational memory access");
        }
        if (request == null) {
            throw new MemoryValidationException("Request body is required");
        }
        if (request.getScope() == null) {
            throw new MemoryValidationException("scope is required");
        }
        if (request.getValue() == null) {
            throw new MemoryValidationException("value is required");
        }

        MemoryScope scope = request.getScope();
        String scopeKey = validateAndVerifyScopeKey(userId, scope, request.getScopeKey(), true);
        String memoryKey = validateKey(request.getMemoryKey(), "memoryKey");
        String valueJson = serializeAndValidateValue(request.getValue());
        String tagsJson = serializeTags(request.getTags());
        String sourceAgentKey = validateSourceAgentKey(userId, request.getSourceAgentKey());
        Long sourceExecutionId = validateSourceExecutionId(userId, request.getSourceExecutionId());

        long now = System.currentTimeMillis();
        Long expiresAt = resolveExpiresAt(request.getTtlSeconds(), request.getExpiresAt(), now);

        Optional<OrganizationalMemoryEntry> existingOpt = memoryRepository
                .findByUserIdAndScopeAndScopeKeyAndMemoryKey(userId, scope, scopeKey, memoryKey);

        boolean created = existingOpt.isEmpty();
        Long expectedVersion = request.getExpectedVersion();
        if (expectedVersion != null) {
            if (created) {
                if (expectedVersion != 0L) {
                    throw new MemoryConflictException(
                            "Version conflict: memory key '" + memoryKey + "' does not exist");
                }
            } else {
                Long actualVersion = existingOpt.get().getVersion();
                if (!expectedVersion.equals(actualVersion)) {
                    throw new MemoryConflictException(
                            "Version conflict for memory key '" + memoryKey + "'; expected "
                                    + expectedVersion + " but found " + actualVersion);
                }
            }
        }

        OrganizationalMemoryEntry entry = existingOpt.orElseGet(() -> OrganizationalMemoryEntry.builder()
                .userId(userId)
                .scope(scope)
                .scopeKey(scopeKey)
                .memoryKey(memoryKey)
                .createdAt(now)
                .build());

        entry.setValueJson(valueJson);
        entry.setTagsJson(tagsJson);
        entry.setSourceAgentKey(sourceAgentKey);
        entry.setSourceExecutionId(sourceExecutionId);
        entry.setExpiresAt(expiresAt);
        entry.setUpdatedAt(now);

        try {
            OrganizationalMemoryEntry saved = memoryRepository.saveAndFlush(entry);
            log.info("Upserted organizational memory entry: id={}, userId={}, scope={}, scopeKey={}, memoryKey={}, created={}",
                    saved.getId(), userId, scope, scopeKey, memoryKey, created);
            return new UpsertMemoryResult(MemoryEntryResponse.fromEntity(saved), created);
        } catch (DataIntegrityViolationException | OptimisticLockingFailureException | OptimisticLockException ex) {
            throw new MemoryConflictException("Concurrent update conflict for memory key '" + memoryKey + "'");
        }
    }

    @Transactional(readOnly = true)
    public MemoryEntryResponse getById(Long id) {
        Long userId = requireCurrentUserId();
        long now = System.currentTimeMillis();
        OrganizationalMemoryEntry entry = memoryRepository.findByIdAndUserId(id, userId)
                .filter(e -> !isExpired(e, now))
                .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found: " + id));
        return MemoryEntryResponse.fromEntity(entry);
    }

    @Transactional(readOnly = true)
    public MemoryEntryResponse lookup(MemoryScope scope, String rawScopeKey, String rawMemoryKey) {
        Long userId = requireCurrentUserId();
        if (scope == null) {
            throw new MemoryValidationException("scope is required");
        }
        String scopeKey = validateAndVerifyScopeKey(userId, scope, rawScopeKey, false);
        String memoryKey = validateKey(rawMemoryKey, "memoryKey");
        long now = System.currentTimeMillis();
        OrganizationalMemoryEntry entry = memoryRepository
                .findByUserIdAndScopeAndScopeKeyAndMemoryKey(userId, scope, scopeKey, memoryKey)
                .filter(e -> !isExpired(e, now))
                .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found for key: " + memoryKey));
        return MemoryEntryResponse.fromEntity(entry);
    }

    @Transactional(readOnly = true)
    public Page<MemoryEntryResponse> list(
            MemoryScope scope,
            String scopeKey,
            String tag,
            String sourceAgentKey,
            String keyPrefix,
            Pageable pageable
    ) {
        Long userId = requireCurrentUserId();
        String normalizedScopeKey = normalizeOptionalFilter(scopeKey, KEY_PATTERN, "scopeKey");
        String normalizedTag = normalizeOptionalFilter(tag, TAG_PATTERN, "tag");
        String normalizedAgentKey = normalizeOptionalFilter(sourceAgentKey, AgentService.AGENT_KEY_PATTERN, "sourceAgentKey");
        String normalizedPrefix = normalizeOptionalFilter(keyPrefix, KEY_PATTERN, "keyPrefix");

        int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
        int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
        Pageable bounded = PageRequest.of(page, size);
        long now = System.currentTimeMillis();

        return memoryRepository.findActiveFiltered(
                        userId,
                        scope,
                        normalizedScopeKey != null ? normalizedScopeKey : "",
                        normalizedAgentKey != null ? normalizedAgentKey : "",
                        normalizedPrefix != null ? normalizedPrefix : "",
                        normalizedTag != null ? "\"" + normalizedTag + "\"" : "",
                        now,
                        bounded
                )
                .map(MemoryEntryResponse::fromEntity);
    }

    @Transactional
    public void delete(Long id) {
        Long userId = requireCurrentUserId();
        OrganizationalMemoryEntry entry = memoryRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found: " + id));
        memoryRepository.delete(entry);
        log.info("Deleted organizational memory entry: id={}, userId={}, scope={}, memoryKey={}",
                id, userId, entry.getScope(), entry.getMemoryKey());
    }

    /**
     * Builds a bounded read-only memory snapshot for DAG execution dispatch.
     * Backward-compatible 2-arg overload merging active ORG ('default') and WORKFLOW (&lt;workflowId&gt;) entries.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> buildExecutionMemorySnapshot(Long userId, Long workflowId) {
        return buildExecutionMemorySnapshot(userId, workflowId, null);
    }

    /**
     * Step 72: Builds a bounded read-only memory snapshot for DAG execution dispatch.
     * Merges active ORG ('default'), WORKFLOW (&lt;workflowId&gt;), and (when unambiguously owned
     * by the same tenant and workflow) EXECUTION (&lt;executionId&gt;) entries, with strict
     * precedence EXECUTION &gt; WORKFLOW &gt; ORG. Returns {@code null} when empty to preserve
     * exact backward compatibility for workflows without memory.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> buildExecutionMemorySnapshot(Long userId, Long workflowId, Long executionId) {
        if (userId == null || workflowId == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        boolean includeExecution = isExecutionOwnedByUserAndWorkflow(userId, workflowId, executionId);

        List<OrganizationalMemoryEntry> entries = includeExecution
                ? memoryRepository.findActiveForExecutionSnapshotWithExecution(
                        userId, String.valueOf(workflowId), String.valueOf(executionId), now
                )
                : memoryRepository.findActiveForExecutionSnapshot(
                        userId, String.valueOf(workflowId), now
                );
        if (entries == null || entries.isEmpty()) {
            return null;
        }

        Map<String, Object> executionEntries = new LinkedHashMap<>();
        Map<String, Object> workflowEntries = new LinkedHashMap<>();
        Map<String, Object> orgEntries = new LinkedHashMap<>();

        for (OrganizationalMemoryEntry entry : entries) {
            Object parsed;
            try {
                parsed = objectMapper.readValue(entry.getValueJson(), Object.class);
            } catch (Exception ex) {
                continue;
            }
            if (entry.getScope() == MemoryScope.EXECUTION) {
                executionEntries.putIfAbsent(entry.getMemoryKey(), parsed);
            } else if (entry.getScope() == MemoryScope.WORKFLOW) {
                workflowEntries.putIfAbsent(entry.getMemoryKey(), parsed);
            } else {
                orgEntries.putIfAbsent(entry.getMemoryKey(), parsed);
            }
        }

        Map<String, Object> merged = new LinkedHashMap<>();
        int totalBytes = 2;
        // Strict precedence: EXECUTION > WORKFLOW > ORG within existing bounds.
        for (Map<String, Object> layer : List.of(executionEntries, workflowEntries, orgEntries)) {
            for (Map.Entry<String, Object> e : layer.entrySet()) {
                if (merged.size() >= MAX_SNAPSHOT_ENTRIES) {
                    break;
                }
                if (merged.containsKey(e.getKey())) {
                    continue;
                }
                int entryBytes = estimateEntryBytes(e.getKey(), e.getValue());
                if (totalBytes + entryBytes > MAX_SNAPSHOT_BYTES) {
                    continue;
                }
                merged.put(e.getKey(), e.getValue());
                totalBytes += entryBytes;
            }
        }

        return merged.isEmpty() ? null : merged;
    }

    /**
     * Step 72: Builds bounded, tenant-isolated per-agent memory snapshots ({@code agentKey -> memoryMap})
     * for active {@link MemoryScope#AGENT} entries belonging to {@code userId} and assigned ACTIVE agents.
     * Keys explicitly defined in {@link MemoryScope#EXECUTION} for this run are excluded so runtime
     * precedence remains strictly {@code ORG < WORKFLOW < AGENT < EXECUTION}.
     * Returns {@code null} when no agent memory applies.
     */
    @Transactional(readOnly = true)
    public Map<String, Map<String, Object>> buildAgentMemorySnapshots(
            Long userId,
            Long workflowId,
            Long executionId,
            Collection<String> rawAgentKeys
    ) {
        if (userId == null || rawAgentKeys == null || rawAgentKeys.isEmpty()) {
            return null;
        }
        Set<String> verifiedAgentKeys = new LinkedHashSet<>();
        for (String raw : rawAgentKeys) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            if (!AgentService.AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
                continue;
            }
            Optional<Agent> ownedActive = agentRepository.findByUserIdAndAgentKey(userId, trimmed)
                    .filter(a -> a.getStatus() == AgentStatus.ACTIVE);
            if (ownedActive.isPresent()) {
                verifiedAgentKeys.add(trimmed);
            }
        }
        if (verifiedAgentKeys.isEmpty()) {
            return null;
        }

        long now = System.currentTimeMillis();
        Set<String> executionOverrideKeys = Collections.emptySet();
        if (workflowId != null && isExecutionOwnedByUserAndWorkflow(userId, workflowId, executionId)) {
            List<String> execKeys = memoryRepository.findActiveExecutionMemoryKeys(
                    userId, String.valueOf(executionId), now
            );
            if (execKeys != null && !execKeys.isEmpty()) {
                executionOverrideKeys = new HashSet<>(execKeys);
            }
        }

        List<OrganizationalMemoryEntry> agentEntries = memoryRepository.findActiveForAgents(
                userId, verifiedAgentKeys, now
        );
        if (agentEntries == null || agentEntries.isEmpty()) {
            return null;
        }

        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        int totalEntries = 0;
        int totalBytes = 2;

        for (OrganizationalMemoryEntry entry : agentEntries) {
            if (totalEntries >= MAX_SNAPSHOT_ENTRIES) {
                break;
            }
            String agentKey = entry.getScopeKey();
            String memoryKey = entry.getMemoryKey();
            if (executionOverrideKeys.contains(memoryKey)) {
                continue;
            }
            Object parsed;
            try {
                parsed = objectMapper.readValue(entry.getValueJson(), Object.class);
            } catch (Exception ex) {
                continue;
            }
            Map<String, Object> perAgent = result.computeIfAbsent(agentKey, k -> new LinkedHashMap<>());
            if (perAgent.containsKey(memoryKey)) {
                continue;
            }
            int entryBytes = estimateEntryBytes(memoryKey, parsed);
            if (totalBytes + entryBytes > MAX_SNAPSHOT_BYTES) {
                continue;
            }
            perAgent.put(memoryKey, parsed);
            totalEntries++;
            totalBytes += entryBytes;
        }

        result.entrySet().removeIf(e -> e.getValue().isEmpty());
        return result.isEmpty() ? null : result;
    }

    public record ExecutionMemoryBundle(
            Map<String, Object> memory,
            Map<String, Map<String, Object>> agentMemories
    ) {}

    /**
     * Step 72: Builds a single, consistently bounded memory bundle ({@code memory} + {@code agentMemories})
     * under one {@code now} timestamp and one combined {@code MAX_SNAPSHOT_ENTRIES} / {@code MAX_SNAPSHOT_BYTES}
     * budget, prioritizing higher-precedence scopes in strict order:
     * {@code EXECUTION > AGENT > WORKFLOW > ORG}.
     */
    @Transactional(readOnly = true)
    public ExecutionMemoryBundle buildExecutionMemoryBundle(
            Long userId,
            Long workflowId,
            Long executionId,
            Collection<String> rawAgentKeys
    ) {
        if (userId == null || workflowId == null) {
            return new ExecutionMemoryBundle(null, null);
        }
        long now = System.currentTimeMillis();
        boolean includeExecution = isExecutionOwnedByUserAndWorkflow(userId, workflowId, executionId);

        List<OrganizationalMemoryEntry> baseEntries = includeExecution
                ? memoryRepository.findActiveForExecutionSnapshotWithExecution(
                        userId, String.valueOf(workflowId), String.valueOf(executionId), now
                )
                : memoryRepository.findActiveForExecutionSnapshot(
                        userId, String.valueOf(workflowId), now
                );

        Map<String, Object> executionEntries = new LinkedHashMap<>();
        Map<String, Object> workflowEntries = new LinkedHashMap<>();
        Map<String, Object> orgEntries = new LinkedHashMap<>();

        if (baseEntries != null) {
            for (OrganizationalMemoryEntry entry : baseEntries) {
                Object parsed = parseEntryValueQuietly(entry);
                if (parsed == null && !"null".equals(entry.getValueJson())) {
                    continue;
                }
                if (entry.getScope() == MemoryScope.EXECUTION) {
                    executionEntries.putIfAbsent(entry.getMemoryKey(), parsed);
                } else if (entry.getScope() == MemoryScope.WORKFLOW) {
                    workflowEntries.putIfAbsent(entry.getMemoryKey(), parsed);
                } else {
                    orgEntries.putIfAbsent(entry.getMemoryKey(), parsed);
                }
            }
        }

        Set<String> verifiedAgentKeys = resolveVerifiedActiveAgentKeys(userId, rawAgentKeys);
        List<OrganizationalMemoryEntry> agentEntries = verifiedAgentKeys.isEmpty()
                ? Collections.emptyList()
                : memoryRepository.findActiveForAgents(userId, verifiedAgentKeys, now);

        Map<String, Object> mergedBase = new LinkedHashMap<>();
        Map<String, Map<String, Object>> mergedAgents = new LinkedHashMap<>();
        Set<String> includedExecutionKeys = new HashSet<>();
        int totalEntries = 0;
        int totalBytes = 4;

        // 1. EXECUTION scope (highest precedence)
        for (Map.Entry<String, Object> e : executionEntries.entrySet()) {
            if (totalEntries >= MAX_SNAPSHOT_ENTRIES) break;
            int entryBytes = estimateEntryBytes(e.getKey(), e.getValue());
            if (totalBytes + entryBytes > MAX_SNAPSHOT_BYTES) continue;
            mergedBase.put(e.getKey(), e.getValue());
            includedExecutionKeys.add(e.getKey());
            totalEntries++;
            totalBytes += entryBytes;
        }

        // 2. AGENT scope (only for verified ACTIVE owned agents; never overrides actually-included EXECUTION keys)
        if (agentEntries != null) {
            for (OrganizationalMemoryEntry entry : agentEntries) {
                if (totalEntries >= MAX_SNAPSHOT_ENTRIES) break;
                String memoryKey = entry.getMemoryKey();
                if (includedExecutionKeys.contains(memoryKey)) continue;
                Object parsed = parseEntryValueQuietly(entry);
                if (parsed == null && !"null".equals(entry.getValueJson())) continue;
                Map<String, Object> perAgent = mergedAgents.computeIfAbsent(entry.getScopeKey(), k -> new LinkedHashMap<>());
                if (perAgent.containsKey(memoryKey)) continue;
                int entryBytes = estimateEntryBytes(memoryKey, parsed);
                if (totalBytes + entryBytes > MAX_SNAPSHOT_BYTES) continue;
                perAgent.put(memoryKey, parsed);
                totalEntries++;
                totalBytes += entryBytes;
            }
        }

        // 3. WORKFLOW scope, then 4. ORG scope
        for (Map<String, Object> layer : List.of(workflowEntries, orgEntries)) {
            for (Map.Entry<String, Object> e : layer.entrySet()) {
                if (totalEntries >= MAX_SNAPSHOT_ENTRIES) break;
                if (mergedBase.containsKey(e.getKey())) continue;
                int entryBytes = estimateEntryBytes(e.getKey(), e.getValue());
                if (totalBytes + entryBytes > MAX_SNAPSHOT_BYTES) continue;
                mergedBase.put(e.getKey(), e.getValue());
                totalEntries++;
                totalBytes += entryBytes;
            }
        }

        mergedAgents.entrySet().removeIf(e -> e.getValue().isEmpty());
        return new ExecutionMemoryBundle(
                mergedBase.isEmpty() ? null : mergedBase,
                mergedAgents.isEmpty() ? null : mergedAgents
        );
    }

    private Object parseEntryValueQuietly(OrganizationalMemoryEntry entry) {
        try {
            return objectMapper.readValue(entry.getValueJson(), Object.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private Set<String> resolveVerifiedActiveAgentKeys(Long userId, Collection<String> rawAgentKeys) {
        if (userId == null || rawAgentKeys == null || rawAgentKeys.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> verified = new LinkedHashSet<>();
        for (String raw : rawAgentKeys) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            if (!AgentService.AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
                continue;
            }
            Optional<Agent> ownedActive = agentRepository.findByUserIdAndAgentKey(userId, trimmed)
                    .filter(a -> a.getStatus() == AgentStatus.ACTIVE);
            if (ownedActive.isPresent()) {
                verified.add(trimmed);
            }
        }
        return verified;
    }

    private boolean isExecutionOwnedByUserAndWorkflow(Long userId, Long workflowId, Long executionId) {
        if (userId == null || workflowId == null || executionId == null || executionId <= 0) {
            return false;
        }
        return workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                .isPresent();
    }

    private int estimateEntryBytes(String key, Object value) {
        try {
            return key.getBytes(StandardCharsets.UTF_8).length
                    + objectMapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8).length
                    + 8;
        } catch (Exception ex) {
            return MAX_SNAPSHOT_BYTES + 1;
        }
    }

    private Long requireCurrentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private String validateAndVerifyScopeKey(Long userId, MemoryScope scope, String rawScopeKey, boolean verifyOwnership) {
        String trimmed = rawScopeKey != null ? rawScopeKey.trim() : "";
        return switch (scope) {
            case ORG -> {
                String resolved = trimmed.isEmpty() ? "default" : trimmed;
                if (!KEY_PATTERN.matcher(resolved).matches()) {
                    throw new MemoryValidationException("scopeKey must match ^[A-Za-z0-9._-]{1,128}$");
                }
                yield resolved;
            }
            case WORKFLOW -> {
                if (trimmed.isEmpty()) {
                    throw new MemoryValidationException("scopeKey is required for WORKFLOW scope");
                }
                long wfId;
                try {
                    wfId = Long.parseLong(trimmed);
                } catch (NumberFormatException ex) {
                    throw new MemoryValidationException("scopeKey must be a numeric workflowId for WORKFLOW scope");
                }
                if (verifyOwnership && workflowRepository.findByIdAndUserId(wfId, userId).isEmpty()) {
                    throw new MemoryNotFoundException("Workflow not found: " + wfId);
                }
                yield String.valueOf(wfId);
            }
            case EXECUTION -> {
                if (trimmed.isEmpty()) {
                    throw new MemoryValidationException("scopeKey is required for EXECUTION scope");
                }
                long execId;
                try {
                    execId = Long.parseLong(trimmed);
                } catch (NumberFormatException ex) {
                    throw new MemoryValidationException("scopeKey must be a numeric executionId for EXECUTION scope");
                }
                if (verifyOwnership) {
                    WorkflowExecution exec = workflowExecutionRepository.findById(execId)
                            .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                            .orElseThrow(() -> new MemoryNotFoundException("Execution not found: " + execId));
                    yield String.valueOf(exec.getId());
                }
                yield String.valueOf(execId);
            }
            case AGENT -> {
                if (trimmed.isEmpty() || !AgentService.AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
                    throw new MemoryValidationException("scopeKey must be a valid agentKey for AGENT scope");
                }
                if (verifyOwnership && agentRepository.findByUserIdAndAgentKey(userId, trimmed).isEmpty()) {
                    throw new MemoryNotFoundException("Agent not found: " + trimmed);
                }
                yield trimmed;
            }
        };
    }

    private String validateKey(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new MemoryValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (!KEY_PATTERN.matcher(trimmed).matches()) {
            throw new MemoryValidationException(field + " must match ^[A-Za-z0-9._-]{1,128}$");
        }
        return trimmed;
    }

    private String normalizeOptionalFilter(String raw, Pattern pattern, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!pattern.matcher(trimmed).matches()) {
            throw new MemoryValidationException(field + " has invalid format");
        }
        return trimmed;
    }

    private String serializeAndValidateValue(Object value) {
        validateValueTree(value, 0);
        try {
            String json = objectMapper.writeValueAsString(value);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
                throw new MemoryValidationException("value exceeds maximum size of " + MAX_VALUE_BYTES + " bytes");
            }
            if (SECRET_REF_PATTERN.matcher(json).find()) {
                throw new MemoryValidationException("value must not contain secret placeholders");
            }
            return json;
        } catch (MemoryValidationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new MemoryValidationException("Failed to serialize value");
        }
    }

    private void validateValueTree(Object value, int depth) {
        if (value == null) {
            return;
        }
        if (depth > MAX_NESTING_DEPTH) {
            throw new MemoryValidationException("value nesting depth exceeds maximum of " + MAX_NESTING_DEPTH);
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() != null ? entry.getKey().toString().trim() : "";
                if (key.isEmpty()) {
                    throw new MemoryValidationException("value object keys must not be blank");
                }
                String normalizedKey = key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
                for (String forbidden : FORBIDDEN_VALUE_KEY_TOKENS) {
                    if (normalizedKey.contains(forbidden)) {
                        throw new MemoryValidationException("value must not contain sensitive key '" + key + "'");
                    }
                }
                validateValueTree(entry.getValue(), depth + 1);
            }
        } else if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                validateValueTree(item, depth + 1);
            }
        } else if (value instanceof String str) {
            validateStringForSecrets(str);
        }
    }

    private void validateStringForSecrets(String str) {
        if (SECRET_REF_PATTERN.matcher(str).find()) {
            throw new MemoryValidationException("value must not contain secret placeholders");
        }
        if (PEM_KEY_PATTERN.matcher(str).find()
                || JWT_PATTERN.matcher(str).find()
                || STANDALONE_AUTH_PATTERN.matcher(str).find()
                || URL_CREDENTIAL_PATTERN.matcher(str).find()) {
            throw new MemoryValidationException("value must not contain credential or secret material");
        }
    }

    private String serializeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return null;
        }
        if (rawTags.size() > MAX_TAGS) {
            throw new MemoryValidationException("tags exceeds maximum of " + MAX_TAGS);
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String tag : rawTags) {
            if (tag == null || tag.isBlank()) {
                throw new MemoryValidationException("tags must not contain blank entries");
            }
            String trimmed = tag.trim();
            if (!TAG_PATTERN.matcher(trimmed).matches()) {
                throw new MemoryValidationException("tag '" + trimmed + "' must match ^[A-Za-z0-9._-]{1,64}$");
            }
            normalized.add(trimmed);
        }
        try {
            return objectMapper.writeValueAsString(new ArrayList<>(normalized));
        } catch (Exception ex) {
            throw new MemoryValidationException("Failed to serialize tags");
        }
    }

    private String validateSourceAgentKey(Long userId, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!AgentService.AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new MemoryValidationException("sourceAgentKey must match ^[A-Za-z0-9._-]{2,64}$");
        }
        if (agentRepository.findByUserIdAndAgentKey(userId, trimmed).isEmpty()) {
            throw new MemoryNotFoundException("Agent not found: " + trimmed);
        }
        return trimmed;
    }

    private Long validateSourceExecutionId(Long userId, Long executionId) {
        if (executionId == null) {
            return null;
        }
        workflowExecutionRepository.findById(executionId)
                .filter(e -> e.getWorkflow() != null && userId.equals(e.getWorkflow().getUserId()))
                .orElseThrow(() -> new MemoryNotFoundException("Execution not found: " + executionId));
        return executionId;
    }

    private Long resolveExpiresAt(Long ttlSeconds, Long expiresAt, long now) {
        if (ttlSeconds != null && expiresAt != null) {
            throw new MemoryValidationException("Specify either ttlSeconds or expiresAt, not both");
        }
        if (ttlSeconds != null) {
            if (ttlSeconds < 1 || ttlSeconds > MAX_TTL_SECONDS) {
                throw new MemoryValidationException("ttlSeconds must be between 1 and " + MAX_TTL_SECONDS);
            }
            return now + (ttlSeconds * 1_000L);
        }
        if (expiresAt != null) {
            if (expiresAt <= now) {
                throw new MemoryValidationException("expiresAt must be in the future");
            }
            return expiresAt;
        }
        return null;
    }

    private boolean isExpired(OrganizationalMemoryEntry entry, long now) {
        return entry.getExpiresAt() != null && entry.getExpiresAt() <= now;
    }
}
