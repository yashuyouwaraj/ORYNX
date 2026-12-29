package com.orynx.memory.semantic;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.MemoryValidationException;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.semantic.SemanticMemoryDtos.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Orchestrates durable transactional-outbox indexing, orphan cleanup, and tenant-isolated
 * semantic/hybrid search over PostgreSQL (authoritative) + Qdrant (vector index).
 */
@Service
@Slf4j
public class SemanticMemoryService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long BASE_RETRY_BACKOFF_MS = 5_000L;
    private static final long MAX_RETRY_BACKOFF_MS = 300_000L;

    private final MemoryEntryRepository memoryRepository;
    private final MemoryVectorOutboxRepository outboxRepository;
    private final EmbeddingProvider embeddingProvider;
    private final VectorStore vectorStore;
    private final SemanticMemoryProperties properties;
    private final MemoryMetrics memoryMetrics;

    @Autowired(required = false)
    private com.orynx.memory.security.ScopeOwnershipVerifier ownershipVerifier;

    @Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    public SemanticMemoryService(
            MemoryEntryRepository memoryRepository,
            MemoryVectorOutboxRepository outboxRepository,
            EmbeddingProvider embeddingProvider,
            VectorStore vectorStore,
            SemanticMemoryProperties properties,
            MemoryMetrics memoryMetrics
    ) {
        this.memoryRepository = memoryRepository;
        this.outboxRepository = outboxRepository;
        this.embeddingProvider = embeddingProvider;
        this.vectorStore = vectorStore;
        this.properties = properties;
        this.memoryMetrics = memoryMetrics;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Enqueues idempotent vector indexing work inside the caller's PostgreSQL transaction.
     * Never calls external embedding providers or Qdrant synchronously inside a DB transaction.
     */
    @Transactional
    public void enqueueIndexOperation(MemoryEntry entry, String operation) {
        if (entry == null || entry.getId() == null) {
            return;
        }
        String op = "DELETE".equalsIgnoreCase(operation) ? "DELETE" : "UPSERT";
        long now = System.currentTimeMillis();
        String hash = "DELETE".equals(op) ? null : sha256Hex(buildIndexText(entry));
        long ver = entry.getVersion() != null ? entry.getVersion() : 0L;
        String eventId = "mem-vec:" + entry.getId() + ":v" + ver + ":" + op + ":" + now;
        outboxRepository.save(MemoryVectorOutboxEntry.builder()
                .eventId(eventId)
                .memoryId(entry.getId())
                .userId(entry.getUserId())
                .orgRefId(entry.getOrgRefId())
                .operation(op)
                .contentHash(hash)
                .status("PENDING")
                .attempts(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build());
        if (memoryMetrics != null) {
            memoryMetrics.recordIndexOutbox("enqueued", op.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Drains due outbox rows into Qdrant WITHOUT holding a PostgreSQL transaction open
     * across external HTTP embedding or Qdrant calls. Uses short claim/finalize transactions
     * when a PlatformTransactionManager is present, and falls back gracefully in unit tests.
     */
    public int processPendingOutboxBatch() {
        if (!properties.isEnabled() || !vectorStore.isConfigured()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int batchSize = Math.max(1, Math.min(properties.getOutboxBatchSize(), 100));
        int maxAttempts = Math.max(1, properties.getOutboxMaxAttempts());
        List<MemoryVectorOutboxEntry> due = claimDueOutbox(maxAttempts, now, batchSize);
        int processed = 0;

        for (MemoryVectorOutboxEntry item : due) {
            String pointId = QdrantVectorStore.stablePointId(item.getMemoryId());
            try {
                if ("DELETE".equals(item.getOperation())) {
                    long qStart = System.nanoTime();
                    vectorStore.deletePoint(pointId);
                    recordQdrant("delete", qStart);
                    runInTx(() -> markCompleted(item, now));
                    if (memoryMetrics != null) {
                        memoryMetrics.recordIndexOutbox("completed", "delete");
                    }
                    processed++;
                    continue;
                }

                MemoryEntry entry = memoryRepository.findByIdAndUserId(item.getMemoryId(), item.getUserId()).orElse(null);
                if (entry == null || (entry.getExpiresAt() != null && entry.getExpiresAt() <= now)) {
                    // Authoritative row deleted or expired -> clean orphan vector idempotently.
                    long qStart = System.nanoTime();
                    vectorStore.deletePoint(pointId);
                    recordQdrant("orphan_delete", qStart);
                    runInTx(() -> markCompleted(item, now));
                    if (memoryMetrics != null) {
                        memoryMetrics.recordIndexOutbox("orphan_cleaned", "delete");
                    }
                    processed++;
                    continue;
                }

                if (!embeddingProvider.isAvailable()) {
                    runInTx(() -> scheduleRetry(item, now, "Embedding provider unavailable", false));
                    continue;
                }

                // External HTTP calls run OUTSIDE any open PostgreSQL transaction.
                long eStart = System.nanoTime();
                float[] vector = embeddingProvider.embed(buildIndexText(entry));
                recordEmbedding("index", eStart, null);

                long qEnsureStart = System.nanoTime();
                vectorStore.ensureCollection(vector.length, properties.getDistance());
                Map<String, Object> payload = buildNonSecretPayload(entry, item.getContentHash());
                vectorStore.upsertPoint(new VectorStore.VectorPoint(pointId, entry.getId(), vector, payload));
                recordQdrant("upsert", qEnsureStart);

                runInTx(() -> {
                    entry.setEmbeddingStatus("INDEXED");
                    entry.setEmbeddingModel(embeddingProvider.modelName());
                    entry.setContentHash(item.getContentHash());
                    entry.setLastIndexError(null);
                    entry.setIndexedAt(now);
                    memoryRepository.save(entry);
                    markCompleted(item, now);
                });
                if (memoryMetrics != null) {
                    memoryMetrics.recordIndexOutbox("completed", "upsert");
                }
                processed++;
            } catch (EmbeddingException ex) {
                recordEmbedding("index", -1L, ex.getCategory().name().toLowerCase(Locale.ROOT));
                runInTx(() -> scheduleRetry(item, now, sanitizeError(ex.getMessage()), ex.isRetryable()));
            } catch (Exception ex) {
                runInTx(() -> scheduleRetry(item, now, sanitizeError(ex.getClass().getSimpleName()), true));
            }
        }
        return processed;
    }

    private List<MemoryVectorOutboxEntry> claimDueOutbox(int maxAttempts, long now, int batchSize) {
        if (transactionManager != null) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            List<MemoryVectorOutboxEntry> claimed = tx.execute(status ->
                    outboxRepository.claimDueBatch(maxAttempts, now, batchSize));
            return claimed != null ? claimed : List.of();
        }
        return outboxRepository.findDueBatch(maxAttempts, now, PageRequest.of(0, batchSize));
    }

    private void runInTx(Runnable action) {
        if (transactionManager != null) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            tx.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    /**
     * Tenant-isolated semantic search with Qdrant-level filtering AND authoritative
     * PostgreSQL post-verification (protects against async deletion/expiry race windows).
     */
    @Transactional(readOnly = true)
    public SemanticSearchResponse search(SemanticSearchRequest request) {
        Long userId = MemoryUserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw new MemoryValidationException("Semantic search query is required");
        }
        if (!properties.isEnabled() || !embeddingProvider.isAvailable() || !vectorStore.isConfigured()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Semantic memory search unavailable: live embedding provider or Qdrant is not configured");
        }
        // Never trust a client-supplied orgRefId without authoritative membership verification.
        if (request.orgRefId() != null && ownershipVerifier != null) {
            ownershipVerifier.resolveAuthorizedOrgRefId(
                    userId, null, request.orgRefId(), MemoryUserContext.getBearerToken());
        }

        int topK = request.topK() != null
                ? Math.max(1, Math.min(request.topK(), properties.getMaxTopK()))
                : Math.max(1, properties.getDefaultTopK());
        double minScore = request.minScore() != null
                ? Math.max(-1.0, Math.min(request.minScore(), 1.0))
                : properties.getMinScore();
        boolean hybrid = Boolean.TRUE.equals(request.hybridRanking());
        long now = System.currentTimeMillis();

        long eStart = System.nanoTime();
        float[] queryVec;
        try {
            queryVec = embeddingProvider.embed(request.query().trim());
            recordEmbedding("search", eStart, null);
        } catch (EmbeddingException ex) {
            recordEmbedding("search", eStart, ex.getCategory().name().toLowerCase(Locale.ROOT));
            throw ex;
        }

        VectorStore.VectorSearchFilter filter = new VectorStore.VectorSearchFilter(
                userId,
                request.orgRefId(),
                request.scope() != null ? request.scope().name() : null,
                request.scopeKey(),
                request.missionId(),
                request.sourceAgentKey(),
                request.tags(),
                now
        );

        long qStart = System.nanoTime();
        List<VectorStore.VectorSearchHit> hits = vectorStore.search(queryVec, filter, topK, minScore);
        recordQdrant("search", qStart);

        String queryLower = request.query().trim().toLowerCase(Locale.ROOT);
        List<SemanticSearchResultItem> verified = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();

        for (VectorStore.VectorSearchHit hit : hits) {
            if (!seenIds.add(hit.memoryId())) {
                continue;
            }
            // Authoritative PostgreSQL re-verification: enforces ownership, orgRefId, expiry, and deletion.
            MemoryEntry entry = memoryRepository.findByIdAndUserId(hit.memoryId(), userId).orElse(null);
            if (entry == null) {
                continue;
            }
            if (request.orgRefId() != null && !Objects.equals(request.orgRefId(), entry.getOrgRefId())) {
                continue;
            }
            if (entry.getExpiresAt() != null && entry.getExpiresAt() <= now) {
                continue;
            }
            if (request.scope() != null && entry.getScope() != request.scope()) {
                continue;
            }
            Map<String, Object> valueMap = parseJsonMap(entry.getValueJson());
            List<String> tags = parseJsonList(entry.getTagsJson());
            double finalScore = hybrid
                    ? computeHybridScore(hit.score(), queryLower, entry, now)
                    : hit.score();

            verified.add(new SemanticSearchResultItem(
                    entry.getId(),
                    entry.getScope(),
                    entry.getScopeKey(),
                    entry.getMemoryKey(),
                    entry.getOrgRefId(),
                    entry.getSourceAgentKey(),
                    entry.getSourceExecutionId(),
                    tags,
                    valueMap,
                    round4(hit.score()),
                    round4(finalScore),
                    entry.getEmbeddingModel(),
                    entry.getUpdatedAt(),
                    entry.getExpiresAt()
            ));
        }

        verified.sort(Comparator.comparingDouble(SemanticSearchResultItem::finalScore).reversed()
                .thenComparing(Comparator.comparingLong(SemanticSearchResultItem::memoryId).reversed()));
        if (memoryMetrics != null) {
            memoryMetrics.recordSearchResults(verified.size());
        }
        return new SemanticSearchResponse(
                true,
                embeddingProvider.providerName(),
                embeddingProvider.modelName(),
                hybrid,
                hits.size(),
                verified,
                null
        );
    }

    @Transactional(readOnly = true)
    public SemanticIndexStatusResponse getStatus() {
        return new SemanticIndexStatusResponse(
                properties.isEnabled(),
                embeddingProvider.isAvailable(),
                embeddingProvider.providerName(),
                embeddingProvider.modelName(),
                embeddingProvider.dimensions(),
                vectorStore.healthCheck(),
                properties.getCollectionName(),
                outboxRepository.countByStatus("PENDING"),
                outboxRepository.countByStatus("FAILED"),
                outboxRepository.countByStatus("COMPLETED")
        );
    }

    @Transactional
    public ReindexResponse reindexCurrentUser(Long orgRefId) {
        Long userId = MemoryUserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        long now = System.currentTimeMillis();
        var page = memoryRepository.findActiveFiltered(userId, null, "", "", "", "", now, PageRequest.of(0, 100));
        int queued = 0;
        for (MemoryEntry entry : page.getContent()) {
            if (orgRefId != null && !Objects.equals(orgRefId, entry.getOrgRefId())) {
                continue;
            }
            enqueueIndexOperation(entry, "UPSERT");
            queued++;
        }
        return new ReindexResponse(queued);
    }

    /**
     * Strictly non-secret metadata payload stored in Qdrant. Raw memory JSON is never duplicated into Qdrant.
     */
    static Map<String, Object> buildNonSecretPayload(MemoryEntry entry, String contentHash) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("memoryId", entry.getId());
        p.put("userId", entry.getUserId());
        if (entry.getOrgRefId() != null) {
            p.put("orgRefId", entry.getOrgRefId());
        }
        p.put("scope", entry.getScope().name());
        p.put("scopeKey", entry.getScopeKey());
        p.put("memoryKey", entry.getMemoryKey());
        if (entry.getSourceAgentKey() != null) {
            p.put("sourceAgentKey", entry.getSourceAgentKey());
        }
        if (entry.getSourceExecutionId() != null) {
            p.put("executionId", entry.getSourceExecutionId());
        }
        p.put("createdAt", entry.getCreatedAt() != null ? entry.getCreatedAt() : 0L);
        p.put("expiresAt", entry.getExpiresAt() != null ? entry.getExpiresAt() : 0L);
        if (contentHash != null) {
            p.put("contentHash", contentHash);
        }
        p.put("tags", parseJsonList(entry.getTagsJson()));
        return p;
    }

    private String buildIndexText(MemoryEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append(entry.getScope().name()).append(' ').append(entry.getMemoryKey());
        List<String> tags = parseJsonList(entry.getTagsJson());
        if (!tags.isEmpty()) {
            sb.append(' ').append(String.join(" ", tags));
        }
        if (entry.getValueJson() != null) {
            sb.append('\n').append(entry.getValueJson());
        }
        return sb.toString();
    }

    private static double computeHybridScore(double vectorScore, String queryLower, MemoryEntry entry, long now) {
        double keywordBoost = 0.0;
        if (!queryLower.isEmpty()) {
            String hay = (entry.getMemoryKey() + " " + (entry.getTagsJson() == null ? "" : entry.getTagsJson()))
                    .toLowerCase(Locale.ROOT);
            if (hay.contains(queryLower)) {
                keywordBoost = 0.12;
            }
        }
        double ageDays = entry.getUpdatedAt() != null
                ? Math.max(0.0, (now - entry.getUpdatedAt()) / 86_400_000.0)
                : 30.0;
        double recencyBoost = 0.05 * Math.exp(-ageDays / 30.0);
        return Math.min(1.0, vectorScore + keywordBoost + recencyBoost);
    }

    private void markCompleted(MemoryVectorOutboxEntry item, long now) {
        item.setStatus("COMPLETED");
        item.setLastError(null);
        item.setUpdatedAt(now);
        outboxRepository.save(item);
    }

    private void scheduleRetry(MemoryVectorOutboxEntry item, long now, String error, boolean retryable) {
        int nextAttempts = (item.getAttempts() != null ? item.getAttempts() : 0) + 1;
        item.setAttempts(nextAttempts);
        item.setStatus("FAILED");
        item.setLastError(error);
        item.setUpdatedAt(now);
        long delay = retryable
                ? Math.min(MAX_RETRY_BACKOFF_MS, BASE_RETRY_BACKOFF_MS * (1L << Math.min(nextAttempts, 6)))
                : MAX_RETRY_BACKOFF_MS;
        item.setNextAttemptAt(now + delay);
        outboxRepository.save(item);
        if (memoryMetrics != null) {
            memoryMetrics.recordIndexOutbox("failed", item.getOperation().toLowerCase(Locale.ROOT));
            if (retryable) {
                memoryMetrics.recordIndexRetry();
            }
        }
    }

    private void recordEmbedding(String op, long startNanos, String errCategory) {
        if (memoryMetrics != null) {
            memoryMetrics.recordEmbedding(op, startNanos >= 0 ? System.nanoTime() - startNanos : -1L, errCategory);
        }
    }

    private void recordQdrant(String op, long startNanos) {
        if (memoryMetrics != null) {
            memoryMetrics.recordQdrant(op, System.nanoTime() - startNanos);
        }
    }

    private static String sanitizeError(String msg) {
        if (msg == null) return "error";
        return msg.length() > 240 ? msg.substring(0, 240) : msg;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }
}
