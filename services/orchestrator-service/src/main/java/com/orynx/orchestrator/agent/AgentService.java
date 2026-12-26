package com.orynx.orchestrator.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.dto.AgentMessageResponse;
import com.orynx.orchestrator.agent.dto.AgentResponse;
import com.orynx.orchestrator.agent.dto.CreateAgentRequest;
import com.orynx.orchestrator.agent.dto.UpdateAgentRequest;
import com.orynx.orchestrator.capability.CapabilityRepository;
import com.orynx.orchestrator.capability.CapabilityStatus;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
public class AgentService {

    public static final Pattern AGENT_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");
    private static final Pattern SECRET_REF_PATTERN = Pattern.compile("\\{\\{secret:[^}]*\\}\\}", Pattern.CASE_INSENSITIVE);
    private static final int MAX_DISPLAY_NAME_LEN = 128;
    private static final int MAX_ROLE_LEN = 64;
    private static final int MAX_METADATA_BYTES = 8_192;
    private static final int MAX_ALLOWED_CAPABILITIES = 64;
    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> FORBIDDEN_METADATA_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "jwt", "authorization",
            "apikey", "api_key", "access_key", "credential", "credentials", "privatekey", "private_key"
    );

    private final AgentRepository agentRepository;
    private final AgentMessageRepository agentMessageRepository;
    private final CapabilityRepository capabilityRepository;
    private final WorkflowTaskRepository workflowTaskRepository;
    private final WorkflowRepository workflowRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    public AgentService(
            AgentRepository agentRepository,
            AgentMessageRepository agentMessageRepository,
            CapabilityRepository capabilityRepository,
            WorkflowTaskRepository workflowTaskRepository,
            WorkflowRepository workflowRepository,
            WorkflowExecutionRepository workflowExecutionRepository
    ) {
        this.agentRepository = agentRepository;
        this.agentMessageRepository = agentMessageRepository;
        this.capabilityRepository = capabilityRepository;
        this.workflowTaskRepository = workflowTaskRepository;
        this.workflowRepository = workflowRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
    }

    @Transactional
    public AgentResponse createAgent(CreateAgentRequest request) {
        Long userId = requireCurrentUserId();
        return createAgentForUser(request, userId);
    }

    @Transactional
    public AgentResponse createAgentForUser(CreateAgentRequest request, Long userId) {
        if (request == null) {
            throw new AgentValidationException("Request body is required");
        }
        String agentKey = validateAgentKey(request.getAgentKey());
        String displayName = validateText(request.getDisplayName(), "displayName", MAX_DISPLAY_NAME_LEN);
        String role = validateText(request.getRole(), "role", MAX_ROLE_LEN);
        String allowedCapsJson = serializeAllowedCapabilities(request.getAllowedCapabilities());
        String metadataJson = serializeMetadata(request.getMetadata());

        if (agentRepository.existsByUserIdAndAgentKey(userId, agentKey)) {
            throw new AgentConflictException("Agent key '" + agentKey + "' already exists");
        }

        long now = System.currentTimeMillis();
        Agent entity = Agent.builder()
                .userId(userId)
                .agentKey(agentKey)
                .displayName(displayName)
                .role(role)
                .status(AgentStatus.ACTIVE)
                .allowedCapabilitiesJson(allowedCapsJson)
                .metadataJson(metadataJson)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            Agent saved = agentRepository.saveAndFlush(entity);
            log.info("Registered agent: id={}, userId={}, agentKey={}, role={}",
                    saved.getId(), userId, saved.getAgentKey(), saved.getRole());
            return AgentResponse.fromEntity(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new AgentConflictException("Agent key '" + agentKey + "' already exists");
        }
    }

    @Transactional(readOnly = true)
    public Page<AgentResponse> listAgents(AgentStatus status, Pageable pageable) {
        Long userId = requireCurrentUserId();
        int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
        int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
        Pageable bounded = PageRequest.of(page, size, Sort.by(Sort.Order.desc("id")));
        Page<Agent> result = status != null
                ? agentRepository.findByUserIdAndStatus(userId, status, bounded)
                : agentRepository.findByUserId(userId, bounded);
        return result.map(AgentResponse::fromEntity);
    }

    @Transactional(readOnly = true)
    public AgentResponse getAgent(Long agentId) {
        Long userId = requireCurrentUserId();
        Agent agent = agentRepository.findByIdAndUserId(agentId, userId)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found: " + agentId));
        return AgentResponse.fromEntity(agent);
    }

    @Transactional(readOnly = true)
    public AgentResponse getAgentByKey(String rawAgentKey) {
        Long userId = requireCurrentUserId();
        String agentKey = validateAgentKey(rawAgentKey);
        Agent agent = agentRepository.findByUserIdAndAgentKey(userId, agentKey)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found: " + agentKey));
        return AgentResponse.fromEntity(agent);
    }

    @Transactional
    public AgentResponse updateAgent(Long agentId, UpdateAgentRequest request) {
        Long userId = requireCurrentUserId();
        if (request == null) {
            throw new AgentValidationException("Request body is required");
        }
        Agent agent = agentRepository.findByIdAndUserId(agentId, userId)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found: " + agentId));

        if (request.getDisplayName() != null) {
            agent.setDisplayName(validateText(request.getDisplayName(), "displayName", MAX_DISPLAY_NAME_LEN));
        }
        if (request.getRole() != null) {
            agent.setRole(validateText(request.getRole(), "role", MAX_ROLE_LEN));
        }
        if (request.getStatus() != null) {
            agent.setStatus(request.getStatus());
        }
        if (request.getAllowedCapabilities() != null) {
            agent.setAllowedCapabilitiesJson(serializeAllowedCapabilities(request.getAllowedCapabilities()));
        }
        if (request.getMetadata() != null) {
            agent.setMetadataJson(serializeMetadata(request.getMetadata()));
        }
        agent.setUpdatedAt(System.currentTimeMillis());

        Agent saved = agentRepository.saveAndFlush(agent);
        log.info("Updated agent: id={}, userId={}, agentKey={}, status={}",
                saved.getId(), userId, saved.getAgentKey(), saved.getStatus());
        return AgentResponse.fromEntity(saved);
    }

    @Transactional
    public void deleteAgent(Long agentId) {
        Long userId = requireCurrentUserId();
        Agent agent = agentRepository.findByIdAndUserId(agentId, userId)
                .orElseThrow(() -> new AgentNotFoundException("Agent not found: " + agentId));

        if (workflowTaskRepository.existsByWorkflowUserIdAndAgentKey(userId, agent.getAgentKey())) {
            throw new AgentConflictException(
                    "Agent '" + agent.getAgentKey() + "' is referenced by existing workflow tasks; disable it via PATCH instead");
        }

        agentRepository.delete(agent);
        log.info("Deleted unreferenced agent: id={}, userId={}, agentKey={}",
                agentId, userId, agent.getAgentKey());
    }

    /**
     * Validates that {@code agentKey} belongs to {@code userId}, is {@code ACTIVE}, and is
     * authorized to execute {@code capabilityKey} (when both a capability binding and an agent
     * allowlist are present).
     */
    @Transactional(readOnly = true)
    public Agent validateAgentAssignment(Long userId, String agentKey, String capabilityKey) {
        String normalizedKey = validateAgentKey(agentKey);
        Agent agent = agentRepository.findByUserIdAndAgentKey(userId, normalizedKey)
                .orElseThrow(() -> new AgentValidationException(
                        "Agent '" + normalizedKey + "' not found for current user"));
        if (agent.getStatus() != AgentStatus.ACTIVE) {
            throw new AgentValidationException(
                    "Agent '" + normalizedKey + "' is " + agent.getStatus() + " and cannot be assigned");
        }
        if (capabilityKey != null && !capabilityKey.isBlank()) {
            List<String> allowed = parseAllowedCapabilities(agent.getAllowedCapabilitiesJson());
            if (!allowed.isEmpty() && !allowed.contains(capabilityKey.trim())) {
                throw new AgentValidationException(
                        "Agent '" + normalizedKey + "' is not authorized to use capability '" + capabilityKey.trim() + "'");
            }
        }
        return agent;
    }

    @Transactional(readOnly = true)
    public List<AgentMessageResponse> listExecutionAgentMessages(Long workflowId, Long executionId) {
        Long userId = requireCurrentUserId();
        workflowRepository.findByIdAndUserId(workflowId, userId)
                .orElseThrow(() -> new WorkflowNotFoundException("Workflow not found: " + workflowId));
        workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException(
                        "Execution " + executionId + " not found for workflow " + workflowId));

        return agentMessageRepository
                .findByExecutionIdAndWorkflowIdAndUserIdOrderByCreatedAtAscIdAsc(executionId, workflowId, userId)
                .stream()
                .map(AgentMessageResponse::fromEntity)
                .toList();
    }

    private Long requireCurrentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private String validateAgentKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new AgentValidationException("agentKey is required");
        }
        String trimmed = raw.trim();
        if (!AGENT_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new AgentValidationException("agentKey must match ^[A-Za-z0-9._-]{2,64}$");
        }
        return trimmed;
    }

    private String validateText(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new AgentValidationException(field + " must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new AgentValidationException(field + " exceeds maximum length of " + maxLen);
        }
        if (SECRET_REF_PATTERN.matcher(trimmed).find()) {
            throw new AgentValidationException(field + " must not contain secret placeholders");
        }
        return trimmed;
    }

    private String serializeAllowedCapabilities(List<String> rawCaps) {
        if (rawCaps == null || rawCaps.isEmpty()) {
            return null;
        }
        if (rawCaps.size() > MAX_ALLOWED_CAPABILITIES) {
            throw new AgentValidationException("allowedCapabilities exceeds maximum of " + MAX_ALLOWED_CAPABILITIES);
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String cap : rawCaps) {
            if (cap == null || cap.isBlank()) {
                throw new AgentValidationException("allowedCapabilities must not contain blank entries");
            }
            String key = cap.trim();
            if (capabilityRepository.findByCapabilityKeyAndStatus(key, CapabilityStatus.ACTIVE).isEmpty()) {
                throw new AgentValidationException("Unknown or inactive capability key: '" + key + "'");
            }
            normalized.add(key);
        }
        try {
            return objectMapper.writeValueAsString(new ArrayList<>(normalized));
        } catch (Exception ex) {
            throw new AgentValidationException("Failed to serialize allowedCapabilities");
        }
    }

    private List<String> parseAllowedCapabilities(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String serializeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        validateMetadataMap(metadata, 0);
        try {
            String json = objectMapper.writeValueAsString(metadata);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_METADATA_BYTES) {
                throw new AgentValidationException("metadata exceeds maximum size of " + MAX_METADATA_BYTES + " bytes");
            }
            if (SECRET_REF_PATTERN.matcher(json).find()) {
                throw new AgentValidationException("metadata must not contain secret placeholders");
            }
            return json;
        } catch (AgentValidationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AgentValidationException("Failed to serialize metadata");
        }
    }

    private void validateMetadataMap(Map<?, ?> map, int depth) {
        if (depth > 4) {
            throw new AgentValidationException("metadata nesting depth exceeds maximum of 4");
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = entry.getKey() != null ? entry.getKey().toString().trim() : "";
            if (key.isEmpty()) {
                throw new AgentValidationException("metadata keys must not be blank");
            }
            String lower = key.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_METADATA_KEYS.contains(lower)) {
                throw new AgentValidationException("metadata must not contain sensitive key '" + key + "'");
            }
            validateMetadataValue(entry.getValue(), depth + 1);
        }
    }

    private void validateMetadataValue(Object value, int depth) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> nested) {
            validateMetadataMap(nested, depth);
        } else if (value instanceof Iterable<?> iterable) {
            if (depth > 4) {
                throw new AgentValidationException("metadata nesting depth exceeds maximum of 4");
            }
            for (Object item : iterable) {
                validateMetadataValue(item, depth + 1);
            }
        } else if (value instanceof String str && SECRET_REF_PATTERN.matcher(str).find()) {
            throw new AgentValidationException("metadata must not contain secret placeholders");
        }
    }

    /**
     * Loads tenant-scoped, non-sensitive agent profiles for execution-time {{agent.*}} template resolution.
     * Never returns credentials, secret placeholders, or unrelated tenant agents.
     */
    @Transactional(readOnly = true)
    public Map<String, Map<String, Object>> buildSafeAgentProfiles(Long userId, java.util.Collection<String> agentKeys) {
        if (userId == null || userId <= 0 || agentKeys == null || agentKeys.isEmpty()) {
            return null;
        }
        java.util.List<String> normalized = agentKeys.stream()
                .filter(k -> k != null && !k.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (normalized.isEmpty()) {
            return null;
        }
        java.util.List<Agent> found = agentRepository.findByUserIdAndAgentKeyIn(userId, normalized);
        if (found == null || found.isEmpty()) {
            return null;
        }
        Map<String, Map<String, Object>> profiles = new LinkedHashMap<>();
        for (Agent agent : found) {
            if (agent == null || agent.getAgentKey() == null || !userId.equals(agent.getUserId())) {
                continue;
            }
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("agentKey", agent.getAgentKey());
            profile.put("userId", agent.getUserId());
            if (agent.getDisplayName() != null) {
                profile.put("displayName", agent.getDisplayName());
            }
            if (agent.getRole() != null) {
                profile.put("role", agent.getRole());
            }
            List<String> allowedCaps = parseAllowedCapabilities(agent.getAllowedCapabilitiesJson());
            if (!allowedCaps.isEmpty()) {
                profile.put("allowedCapabilities", allowedCaps);
            }
            Map<String, Object> safeMeta = parseSafeMetadata(agent.getMetadataJson());
            if (!safeMeta.isEmpty()) {
                profile.put("metadata", safeMeta);
            }
            profiles.put(agent.getAgentKey(), java.util.Collections.unmodifiableMap(profile));
        }
        return profiles.isEmpty() ? null : java.util.Collections.unmodifiableMap(profiles);
    }

    private Map<String, Object> parseSafeMetadata(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) {
            return java.util.Collections.emptyMap();
        }
        try {
            Map<String, Object> raw = objectMapper.readValue(metadataJson, new TypeReference<>() {});
            return sanitizeMetadataMap(raw, 0);
        } catch (Exception ex) {
            log.warn("Skipping unreadable agent metadata JSON during profile assembly: {}", ex.getMessage());
            return java.util.Collections.emptyMap();
        }
    }

    private Map<String, Object> sanitizeMetadataMap(Map<?, ?> raw, int depth) {
        if (raw == null || raw.isEmpty() || depth > 4) {
            return java.util.Collections.emptyMap();
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = entry.getKey().toString().trim();
            if (key.isEmpty() || FORBIDDEN_METADATA_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            Object safeVal = sanitizeMetadataValue(entry.getValue(), depth + 1);
            if (safeVal != null) {
                clean.put(key, safeVal);
            }
        }
        return clean;
    }

    private Object sanitizeMetadataValue(Object value, int depth) {
        if (value == null || depth > 4) {
            return null;
        }
        if (value instanceof Map<?, ?> nested) {
            Map<String, Object> cleanNested = sanitizeMetadataMap(nested, depth);
            return cleanNested.isEmpty() ? null : cleanNested;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> items = new ArrayList<>();
            for (Object item : iterable) {
                Object cleanItem = sanitizeMetadataValue(item, depth + 1);
                if (cleanItem != null) {
                    items.add(cleanItem);
                }
            }
            return items;
        }
        if (value instanceof String str) {
            if (SECRET_REF_PATTERN.matcher(str).find()) {
                return null;
            }
            return com.orynx.orchestrator.common.observability.ObservabilitySanitizer.redactSensitiveText(str);
        }
        return value;
    }
}
