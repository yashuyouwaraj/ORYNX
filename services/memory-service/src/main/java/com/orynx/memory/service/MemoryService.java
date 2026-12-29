package com.orynx.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.dto.ExecutionMemoryBundleResponse;
import com.orynx.memory.dto.ExecutionSnapshotRequest;
import com.orynx.memory.dto.InternalUpsertMemoryRequest;
import com.orynx.memory.dto.MemoryEntryResponse;
import com.orynx.memory.dto.UpsertMemoryRequest;
import com.orynx.memory.dto.UpsertMemoryResult;
import com.orynx.memory.exception.MemoryConflictException;
import com.orynx.memory.exception.MemoryNotFoundException;
import com.orynx.memory.exception.MemoryValidationException;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import jakarta.persistence.OptimisticLockException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Standalone durable organizational memory service preserving exact behavioral parity
 * with orchestrator-service Steps 66 and 72 (tenant isolation, secret rejection, bounds,
 * optimistic locking, TTL filtering, and ORG < WORKFLOW < AGENT < EXECUTION snapshot precedence).
 */
@Service
@Slf4j
public class MemoryService {

    public static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    public static final Pattern TAG_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    public static final Pattern AGENT_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");

    private static final Pattern SECRET_REF_PATTERN = Pattern.compile("\\{\\{secret:[^}]*\\}\\}", Pattern.CASE_INSENSITIVE);
    private static final Pattern PEM_KEY_PATTERN = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    private static final Pattern JWT_PATTERN = Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    private static final Pattern STANDALONE_AUTH_PATTERN = Pattern.compile(
            "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9\\-._~+/]{6,}={0,2}(\\s|$|[,;\"'&\\]})])"
    );
    private static final Pattern URL_CREDENTIAL_PATTERN = Pattern.compile("://[^\\s:/@]+:[^\\s@]+@");

    public static final int MAX_VALUE_BYTES = 16_384;
    public static final int MAX_NESTING_DEPTH = 6;
    public static final int MAX_TAGS = 16;
    public static final int MAX_PAGE_SIZE = 100;
    public static final long MAX_TTL_SECONDS = 31_536_000L;
    public static final int MAX_SNAPSHOT_ENTRIES = 64;
    public static final int MAX_SNAPSHOT_BYTES = 32_768;

    private static final Set<String> FORBIDDEN_VALUE_KEY_TOKENS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "jwt", "authorization",
            "apikey", "accesskey", "credential", "privatekey", "bearer", "clientsecret"
    );

    private final MemoryEntryRepository memoryRepository;
    private final ScopeOwnershipVerifier ownershipVerifier;
    private final MemoryMetrics memoryMetrics;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired(required = false)
    private com.orynx.memory.semantic.SemanticMemoryService semanticMemoryService;

    public MemoryService(
            MemoryEntryRepository memoryRepository,
            ScopeOwnershipVerifier ownershipVerifier
    ) {
        this(memoryRepository, ownershipVerifier, null);
    }

    @Autowired
    public MemoryService(
            MemoryEntryRepository memoryRepository,
            ScopeOwnershipVerifier ownershipVerifier,
            @Autowired(required = false) MemoryMetrics memoryMetrics
    ) {
        this.memoryRepository = memoryRepository;
        this.ownershipVerifier = ownershipVerifier;
        this.memoryMetrics = memoryMetrics;
    }

    @Transactional
    public UpsertMemoryResult upsert(UpsertMemoryRequest request) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            Long userId = requireCurrentUserId();
            String bearerToken = MemoryUserContext.getBearerToken();
            UpsertMemoryResult result = upsertForUser(userId, bearerToken, request);
            outcome = result.created() ? "created" : "updated";
            return result;
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("upsert", outcome, startNanos);
        }
    }

    @Transactional
    public UpsertMemoryResult upsertInternal(InternalUpsertMemoryRequest request, String forwardedBearerToken) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            if (request == null || request.getUserId() == null || request.getUserId() <= 0) {
                throw new MemoryValidationException("Valid tenant userId is required");
            }
            UpsertMemoryRequest upsertReq = UpsertMemoryRequest.builder()
                    .scope(request.getScope())
                    .scopeKey(request.getScopeKey())
                    .orgKey(request.getOrgKey())
                    .memoryKey(request.getMemoryKey())
                    .value(request.getValue())
                    .tags(request.getTags())
                    .sourceAgentKey(request.getSourceAgentKey())
                    .sourceExecutionId(request.getSourceExecutionId())
                    .ttlSeconds(request.getTtlSeconds())
                    .expiresAt(request.getExpiresAt())
                    .expectedVersion(request.getExpectedVersion())
                    .build();
            UpsertMemoryResult result = upsertForUser(request.getUserId(), forwardedBearerToken, upsertReq);
            outcome = result.created() ? "created" : "updated";
            return result;
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("upsert", outcome, startNanos);
        }
    }

    private UpsertMemoryResult upsertForUser(Long userId, String bearerToken, UpsertMemoryRequest request) {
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
        String scopeKey = validateAndVerifyScopeKey(userId, scope, request.getScopeKey(), true, bearerToken);
        String memoryKey = validateKey(request.getMemoryKey(), "memoryKey");
        Long authoritativeOrgRefId = resolveAuthoritativeOrgRefId(userId, scope, scopeKey, request.getOrgKey(), bearerToken);
        String valueJson = serializeAndValidateValue(request.getValue());
        String tagsJson = serializeTags(request.getTags());
        String sourceAgentKey = validateSourceAgentKey(userId, request.getSourceAgentKey(), bearerToken);
        Long sourceExecutionId = validateSourceExecutionId(userId, request.getSourceExecutionId(), bearerToken);

        long now = System.currentTimeMillis();
        Long expiresAt = resolveExpiresAt(request.getTtlSeconds(), request.getExpiresAt(), now);

        Optional<MemoryEntry> existingOpt = memoryRepository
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

        MemoryEntry entry = existingOpt.orElseGet(() -> MemoryEntry.builder()
                .userId(userId)
                .orgRefId(authoritativeOrgRefId)
                .scope(scope)
                .scopeKey(scopeKey)
                .memoryKey(memoryKey)
                .createdAt(now)
                .build());

        if (!created && entry.getOrgRefId() != null && authoritativeOrgRefId != null
                && !Objects.equals(entry.getOrgRefId(), authoritativeOrgRefId)) {
            throw new UnauthorizedException("Cross-organization memory overwrite denied for key '" + memoryKey + "'");
        }
        if (entry.getOrgRefId() == null && authoritativeOrgRefId != null) {
            entry.setOrgRefId(authoritativeOrgRefId);
        }

        entry.setValueJson(valueJson);
        entry.setTagsJson(tagsJson);
        entry.setSourceAgentKey(sourceAgentKey);
        entry.setSourceExecutionId(sourceExecutionId);
        entry.setExpiresAt(expiresAt);
        entry.setUpdatedAt(now);

        try {
            MemoryEntry saved = memoryRepository.saveAndFlush(entry);
            if (semanticMemoryService != null) {
                semanticMemoryService.enqueueIndexOperation(saved, "UPSERT");
            }
            log.info("Upserted memory entry: id={}, userId={}, scope={}, scopeKey={}, memoryKey={}, created={}",
                    saved.getId(), userId, scope, scopeKey, memoryKey, created);
            return new UpsertMemoryResult(MemoryEntryResponse.fromEntity(saved), created);
        } catch (DataIntegrityViolationException | OptimisticLockingFailureException | OptimisticLockException ex) {
            throw new MemoryConflictException("Concurrent update conflict for memory key '" + memoryKey + "'");
        }
    }

    private Long resolveAuthoritativeOrgRefId(
            Long userId,
            MemoryScope scope,
            String scopeKey,
            String requestedOrgKey,
            String bearerToken
    ) {
        Long scopeOrgId = null;
        if (scope == MemoryScope.WORKFLOW) {
            try {
                scopeOrgId = ownershipVerifier.resolveWorkflowOrgRefId(userId, Long.parseLong(scopeKey), bearerToken);
            } catch (NumberFormatException ignored) {
                scopeOrgId = null;
            }
        } else if (scope == MemoryScope.EXECUTION) {
            try {
                scopeOrgId = ownershipVerifier.resolveExecutionOrgRefId(userId, Long.parseLong(scopeKey), null, bearerToken);
            } catch (NumberFormatException ignored) {
                scopeOrgId = null;
            }
        }

        Long requestedOrgId = null;
        if (requestedOrgKey != null && !requestedOrgKey.isBlank()) {
            requestedOrgId = ownershipVerifier.resolveAuthorizedOrgRefId(userId, requestedOrgKey.trim(), null, bearerToken);
        }

        if (scopeOrgId != null && requestedOrgId != null && !Objects.equals(scopeOrgId, requestedOrgId)) {
            throw new UnauthorizedException("Requested organization does not match authoritative scope organization");
        }
        if (scopeOrgId != null) {
            return scopeOrgId;
        }
        if (requestedOrgId != null) {
            return requestedOrgId;
        }
        if (scope == MemoryScope.ORG && !"default".equals(scopeKey)) {
            // Non-default ORG scope key must resolve authoritatively via orchestrator.
            return ownershipVerifier.resolveAuthorizedOrgRefId(userId, scopeKey, null, bearerToken);
        }
        return null;
    }

    @Transactional(readOnly = true)
    public MemoryEntryResponse getById(Long id) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            Long userId = requireCurrentUserId();
            long now = System.currentTimeMillis();
            MemoryEntry entry = memoryRepository.findByIdAndUserId(id, userId)
                    .filter(e -> !isExpired(e, now))
                    .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found: " + id));
            outcome = "success";
            return MemoryEntryResponse.fromEntity(entry);
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("get", outcome, startNanos);
        }
    }

    @Transactional(readOnly = true)
    public MemoryEntryResponse lookup(MemoryScope scope, String rawScopeKey, String rawMemoryKey) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            Long userId = requireCurrentUserId();
            if (scope == null) {
                throw new MemoryValidationException("scope is required");
            }
            String scopeKey = validateAndVerifyScopeKey(userId, scope, rawScopeKey, false, null);
            String memoryKey = validateKey(rawMemoryKey, "memoryKey");
            long now = System.currentTimeMillis();
            MemoryEntry entry = memoryRepository
                    .findByUserIdAndScopeAndScopeKeyAndMemoryKey(userId, scope, scopeKey, memoryKey)
                    .filter(e -> !isExpired(e, now))
                    .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found for key: " + memoryKey));
            outcome = "success";
            return MemoryEntryResponse.fromEntity(entry);
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("lookup", outcome, startNanos);
        }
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
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            Long userId = requireCurrentUserId();
            String normalizedScopeKey = normalizeOptionalFilter(scopeKey, KEY_PATTERN, "scopeKey");
            String normalizedTag = normalizeOptionalFilter(tag, TAG_PATTERN, "tag");
            String normalizedAgentKey = normalizeOptionalFilter(sourceAgentKey, AGENT_KEY_PATTERN, "sourceAgentKey");
            String normalizedPrefix = normalizeOptionalFilter(keyPrefix, KEY_PATTERN, "keyPrefix");

            int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
            int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
            Pageable bounded = PageRequest.of(page, size);
            long now = System.currentTimeMillis();

            Page<MemoryEntryResponse> result = memoryRepository.findActiveFiltered(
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
            outcome = "success";
            return result;
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("list", outcome, startNanos);
        }
    }

    @Transactional
    public void delete(Long id) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            Long userId = requireCurrentUserId();
            MemoryEntry entry = memoryRepository.findByIdAndUserId(id, userId)
                    .orElseThrow(() -> new MemoryNotFoundException("Memory entry not found: " + id));
            memoryRepository.delete(entry);
            if (semanticMemoryService != null) {
                semanticMemoryService.enqueueIndexOperation(entry, "DELETE");
            }
            log.info("Deleted memory entry: id={}, userId={}, scope={}, memoryKey={}",
                    id, userId, entry.getScope(), entry.getMemoryKey());
            outcome = "success";
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("delete", outcome, startNanos);
        }
    }

    /**
     * Builds a bounded execution memory bundle ({@code memory} + {@code agentMemories})
     * under a single timestamp and combined {@code MAX_SNAPSHOT_ENTRIES} (64) / {@code MAX_SNAPSHOT_BYTES} (32 KB)
     * budget with strict precedence: {@code EXECUTION > AGENT > WORKFLOW > ORG}.
     */
    @Transactional(readOnly = true)
    public ExecutionMemoryBundleResponse buildExecutionMemoryBundle(
            ExecutionSnapshotRequest request,
            String forwardedBearerToken
    ) {
        long startNanos = System.nanoTime();
        String outcome = "error";
        try {
            if (request == null || request.getUserId() == null || request.getUserId() <= 0) {
                throw new MemoryValidationException("Valid tenant userId is required");
            }
            if (request.getWorkflowId() == null || request.getWorkflowId() <= 0) {
                throw new MemoryValidationException("Valid workflowId is required");
            }

            Long userId = request.getUserId();
            Long workflowId = request.getWorkflowId();
            Long executionId = request.getExecutionId();
            long now = System.currentTimeMillis();

            boolean includeExecution = executionId != null && executionId > 0
                    && ownershipVerifier.ownsExecution(userId, executionId, workflowId, forwardedBearerToken);

            List<MemoryEntry> baseEntries = includeExecution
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
                for (MemoryEntry entry : baseEntries) {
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

            Set<String> verifiedAgentKeys = resolveVerifiedActiveAgentKeys(userId, request.getAgentKeys(), forwardedBearerToken);
            List<MemoryEntry> agentEntries = verifiedAgentKeys.isEmpty()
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

            // 2. AGENT scope (never overrides included EXECUTION keys)
            if (agentEntries != null) {
                for (MemoryEntry entry : agentEntries) {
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
            outcome = "success";
            if (memoryMetrics != null) {
                memoryMetrics.recordSnapshotEntries(totalEntries);
            }
            return new ExecutionMemoryBundleResponse(
                    mergedBase.isEmpty() ? null : mergedBase,
                    mergedAgents.isEmpty() ? null : mergedAgents
            );
        } catch (RuntimeException ex) {
            outcome = classifyOutcome(ex);
            throw ex;
        } finally {
            recordMetric("snapshot", outcome, startNanos);
        }
    }

    private void recordMetric(String operation, String outcome, long startNanos) {
        if (memoryMetrics != null) {
            memoryMetrics.recordOperation(operation, outcome, System.nanoTime() - startNanos);
        }
    }

    private static String classifyOutcome(RuntimeException ex) {
        if (ex instanceof MemoryNotFoundException) {
            return "not_found";
        }
        if (ex instanceof MemoryValidationException) {
            return "validation_error";
        }
        if (ex instanceof MemoryConflictException) {
            return "conflict";
        }
        if (ex instanceof UnauthorizedException) {
            return "unauthorized";
        }
        return "error";
    }

    private Object parseEntryValueQuietly(MemoryEntry entry) {
        try {
            return objectMapper.readValue(entry.getValueJson(), Object.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private Set<String> resolveVerifiedActiveAgentKeys(Long userId, Collection<String> rawAgentKeys, String bearerToken) {
        if (userId == null || rawAgentKeys == null || rawAgentKeys.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> verified = new LinkedHashSet<>();
        for (String raw : rawAgentKeys) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            if (!AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
                continue;
            }
            if (ownershipVerifier.ownsAgent(userId, trimmed, true, bearerToken)) {
                verified.add(trimmed);
            }
        }
        return verified;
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
        Long userId = MemoryUserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private String validateAndVerifyScopeKey(
            Long userId,
            MemoryScope scope,
            String rawScopeKey,
            boolean verifyOwnership,
            String bearerToken
    ) {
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
                if (verifyOwnership && !ownershipVerifier.ownsWorkflow(userId, wfId, bearerToken)) {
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
                if (verifyOwnership && !ownershipVerifier.ownsExecution(userId, execId, null, bearerToken)) {
                    throw new MemoryNotFoundException("Execution not found: " + execId);
                }
                yield String.valueOf(execId);
            }
            case AGENT -> {
                if (trimmed.isEmpty() || !AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
                    throw new MemoryValidationException("scopeKey must be a valid agentKey for AGENT scope");
                }
                if (verifyOwnership && !ownershipVerifier.ownsAgent(userId, trimmed, false, bearerToken)) {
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

    private String validateSourceAgentKey(Long userId, String raw, String bearerToken) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new MemoryValidationException("sourceAgentKey must match ^[A-Za-z0-9._-]{2,64}$");
        }
        if (!ownershipVerifier.ownsAgent(userId, trimmed, false, bearerToken)) {
            throw new MemoryNotFoundException("Agent not found: " + trimmed);
        }
        return trimmed;
    }

    private Long validateSourceExecutionId(Long userId, Long executionId, String bearerToken) {
        if (executionId == null) {
            return null;
        }
        if (!ownershipVerifier.ownsExecution(userId, executionId, null, bearerToken)) {
            throw new MemoryNotFoundException("Execution not found: " + executionId);
        }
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

    private boolean isExpired(MemoryEntry entry, long now) {
        return entry.getExpiresAt() != null && entry.getExpiresAt() <= now;
    }
}
