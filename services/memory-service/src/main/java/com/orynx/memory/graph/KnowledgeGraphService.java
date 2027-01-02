package com.orynx.memory.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.exception.MemoryValidationException;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Authoritative PostgreSQL knowledge graph with optional Neo4j outbox synchronization.
 * Enforces strict tenant/org ownership verification and secret filtering on every write/read.
 */
@Service
@Slf4j
public class KnowledgeGraphService {

    public record UpsertNodeRequest(
            String nodeId,
            String orgKey,
            Long orgRefId,
            String nodeType,
            String label,
            String provenanceRef,
            String propertiesJson,
            Long ttlSeconds
    ) {}

    public record UpsertEdgeRequest(
            String orgKey,
            Long orgRefId,
            String sourceNodeId,
            String targetNodeId,
            String relationType,
            String provenanceRef,
            Double weight,
            String propertiesJson
    ) {}

    public record GraphSnapshotResponse(
            String backend,
            List<MemoryGraphNodeEntity> nodes,
            List<MemoryGraphEdgeEntity> edges
    ) {}

    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(Bearer\\s+\\S+|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?:api[_-]?key|password|secret|token)\\s*[:=]\\s*\\S+)"
    );
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MemoryGraphNodeRepository nodeRepository;
    private final MemoryGraphEdgeRepository edgeRepository;
    private final MemoryGraphOutboxRepository outboxRepository;
    private final KnowledgeGraphClient graphClient;
    private final ScopeOwnershipVerifier ownershipVerifier;

    @Autowired
    public KnowledgeGraphService(
            MemoryGraphNodeRepository nodeRepository,
            MemoryGraphEdgeRepository edgeRepository,
            MemoryGraphOutboxRepository outboxRepository,
            KnowledgeGraphClient graphClient,
            @Autowired(required = false) ScopeOwnershipVerifier ownershipVerifier
    ) {
        this.nodeRepository = nodeRepository;
        this.edgeRepository = edgeRepository;
        this.outboxRepository = outboxRepository;
        this.graphClient = graphClient;
        this.ownershipVerifier = ownershipVerifier;
    }

    @Transactional
    public MemoryGraphNodeEntity upsertNode(Long userId, String bearerToken, UpsertNodeRequest req) {
        requireUser(userId);
        if (req == null || isBlank(req.nodeType()) || isBlank(req.label())) {
            throw new MemoryValidationException("nodeType and label are required");
        }
        Long orgRefId = resolveOrg(userId, req.orgKey(), req.orgRefId(), bearerToken);
        String nodeId = !isBlank(req.nodeId()) ? req.nodeId().trim() : "gn-" + UUID.randomUUID().toString().substring(0, 12);

        Optional<MemoryGraphNodeEntity> existing = nodeRepository.findByNodeId(nodeId);
        if (existing.isPresent() && !Objects.equals(existing.get().getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for graph node: " + nodeId);
        }

        long now = System.currentTimeMillis();
        Long expiresAt = req.ttlSeconds() != null && req.ttlSeconds() > 0 ? now + req.ttlSeconds() * 1000L : null;
        MemoryGraphNodeEntity entity = existing.orElseGet(() -> MemoryGraphNodeEntity.builder()
                .nodeId(nodeId).userId(userId).createdAt(now).build());
        entity.setOrgRefId(orgRefId);
        entity.setNodeType(req.nodeType().trim().toUpperCase(Locale.ROOT));
        entity.setLabel(redact(req.label().trim()));
        entity.setProvenanceRef(req.provenanceRef());
        entity.setPropertiesJson(redact(req.propertiesJson()));
        entity.setExpiresAt(expiresAt);
        entity.setUpdatedAt(now);

        MemoryGraphNodeEntity saved = nodeRepository.save(entity);
        enqueueOutbox("UPSERT", "NODE", saved.getNodeId(), saved);
        return saved;
    }

    @Transactional
    public MemoryGraphEdgeEntity upsertEdge(Long userId, String bearerToken, UpsertEdgeRequest req) {
        requireUser(userId);
        if (req == null || isBlank(req.sourceNodeId()) || isBlank(req.targetNodeId()) || isBlank(req.relationType())) {
            throw new MemoryValidationException("sourceNodeId, targetNodeId, and relationType are required");
        }
        Long orgRefId = resolveOrg(userId, req.orgKey(), req.orgRefId(), bearerToken);

        MemoryGraphNodeEntity src = nodeRepository.findByNodeId(req.sourceNodeId().trim())
                .orElseThrow(() -> new MemoryValidationException("Source node not found: " + req.sourceNodeId()));
        MemoryGraphNodeEntity tgt = nodeRepository.findByNodeId(req.targetNodeId().trim())
                .orElseThrow(() -> new MemoryValidationException("Target node not found: " + req.targetNodeId()));
        if (!Objects.equals(src.getUserId(), userId) || !Objects.equals(tgt.getUserId(), userId)) {
            throw new UnauthorizedException("Cannot link graph nodes owned by another user");
        }

        long now = System.currentTimeMillis();
        MemoryGraphEdgeEntity saved = edgeRepository.save(MemoryGraphEdgeEntity.builder()
                .edgeId("ge-" + UUID.randomUUID().toString().substring(0, 12))
                .userId(userId)
                .orgRefId(orgRefId)
                .sourceNodeId(src.getNodeId())
                .targetNodeId(tgt.getNodeId())
                .relationType(req.relationType().trim().toUpperCase(Locale.ROOT))
                .provenanceRef(req.provenanceRef())
                .weight(req.weight() != null ? req.weight() : 1.0)
                .propertiesJson(redact(req.propertiesJson()))
                .createdAt(now)
                .build());
        enqueueOutbox("UPSERT", "EDGE", saved.getEdgeId(), saved);
        return saved;
    }

    @Transactional(readOnly = true)
    public GraphSnapshotResponse getSnapshot(Long userId, String bearerToken, String orgKey, Long orgRefId) {
        requireUser(userId);
        Long resolvedOrg = resolveOrg(userId, orgKey, orgRefId, bearerToken);
        List<MemoryGraphNodeEntity> nodes = resolvedOrg != null
                ? nodeRepository.findByUserIdAndOrgRefIdOrderByUpdatedAtDescIdDesc(userId, resolvedOrg)
                : nodeRepository.findByUserIdOrderByUpdatedAtDescIdDesc(userId);
        List<MemoryGraphEdgeEntity> edges = resolvedOrg != null
                ? edgeRepository.findByUserIdAndOrgRefIdOrderByCreatedAtDescIdDesc(userId, resolvedOrg)
                : edgeRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId);
        long now = System.currentTimeMillis();
        List<MemoryGraphNodeEntity> liveNodes = nodes.stream()
                .filter(n -> n.getExpiresAt() == null || n.getExpiresAt() > now)
                .toList();
        return new GraphSnapshotResponse(graphClient.backendName(), liveNodes, edges);
    }

    @Transactional
    public int drainOutboxOnce() {
        if (!graphClient.isEnabled()) {
            return 0;
        }
        int synced = 0;
        for (MemoryGraphOutboxEntity item : outboxRepository.findTop50ByStatusOrderByCreatedAtAsc("PENDING")) {
            try {
                if ("NODE".equals(item.getEntityType())) {
                    nodeRepository.findByNodeId(item.getEntityId()).ifPresent(graphClient::syncNode);
                } else if ("EDGE".equals(item.getEntityType())) {
                    edgeRepository.findByEdgeId(item.getEntityId()).ifPresent(graphClient::syncEdge);
                }
                item.setStatus("SYNCED");
                item.setAttempts(item.getAttempts() + 1);
                item.setUpdatedAt(System.currentTimeMillis());
                outboxRepository.save(item);
                synced++;
            } catch (Exception ex) {
                item.setAttempts(item.getAttempts() + 1);
                item.setLastError(redact(ex.getMessage()));
                item.setStatus(item.getAttempts() >= 5 ? "FAILED" : "PENDING");
                item.setUpdatedAt(System.currentTimeMillis());
                outboxRepository.save(item);
            }
        }
        return synced;
    }

    private void enqueueOutbox(String op, String entityType, String entityId, Object payload) {
        long now = System.currentTimeMillis();
        String json;
        try {
            json = MAPPER.writeValueAsString(payload);
        } catch (Exception ex) {
            json = "{}";
        }
        outboxRepository.save(MemoryGraphOutboxEntity.builder()
                .eventId("gout-" + UUID.randomUUID().toString().substring(0, 12))
                .operation(op)
                .entityType(entityType)
                .entityId(entityId)
                .payloadJson(json)
                .status("PENDING")
                .attempts(0)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private Long resolveOrg(Long userId, String orgKey, Long orgRefId, String bearerToken) {
        if ((orgKey == null || orgKey.isBlank()) && orgRefId == null) {
            return null;
        }
        if (ownershipVerifier == null) {
            throw new UnauthorizedException("Organization ownership verification unavailable");
        }
        Long resolved = ownershipVerifier.resolveAuthorizedOrgRefId(userId, orgKey, orgRefId, bearerToken);
        if (resolved == null) {
            throw new UnauthorizedException("Unauthorized organization context for knowledge graph");
        }
        return resolved;
    }

    private static String redact(String input) {
        if (input == null || input.isEmpty()) return input;
        return SECRET_PATTERN.matcher(input).replaceAll("[REDACTED]");
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
