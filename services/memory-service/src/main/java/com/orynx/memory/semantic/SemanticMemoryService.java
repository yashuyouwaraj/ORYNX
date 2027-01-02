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

    public enum FailureClassification {
        RETRYABLE,
        NON_RETRYABLE,
        TERMINAL
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long BASE_RETRY_BACKOFF_MS = 5_000L;
    private static final long MAX_RETRY_BACKOFF_MS = 300_000L;
    private static final int REINDEX_PAGE_SIZE = 100;
    private static final int REINDEX_MAX_PAGES = 100;
    private static final java.util.regex.Pattern ERROR_SECRET_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(Bearer\\s+\\S+|eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?:api[_-]?key|password|secret|token|x-service-auth)\\s*[:=]\\s*\\S+)"
    );

    private final MemoryEntryRepository memoryRepository;
    private final MemoryVectorOutboxRepository outboxRepository;
    private final EmbeddingProvider embeddingProvider;
    private final VectorStore vectorStore;
    private final SemanticMemoryProperties properties;
    private final MemoryMetrics memoryMetrics;
    private final String instanceWorkerId;
    private final SemanticMemoryOrganizationAccessPolicy accessPolicy;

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
        this.instanceWorkerId = "memory-worker-" + UUID.randomUUID().toString().substring(0, 8);
        this.accessPolicy = new SemanticMemoryOrganizationAccessPolicy(properties, null);
    }

    boolean isIndexerEnabled() {
        return properties.isEnabled() && properties.isIndexerEnabled();
    }

    String resolveWorkerId() {
        String configured = properties.getWorkerId();
        return (configured != null && !configured.isBlank()) ? configured.trim() : instanceWorkerId;
    }

    void recordClaimConflict() {
        if (memoryMetrics != null) {
            memoryMetrics.recordClaimConflict();
        }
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
     * When semantic memory is disabled:
     * - {@code UPSERT} is suppressed to avoid unbounded backlog (authoritative PG row preserved; reindex on activation).
     * - {@code DELETE} is enqueued ONLY if the entry was previously indexed, so Qdrant cleanup is never lost.
     */
    @Transactional
    public void enqueueIndexOperation(MemoryEntry entry, String operation) {
        if (entry == null || entry.getId() == null) {
            return;
        }
        String op = "DELETE".equalsIgnoreCase(operation) ? "DELETE" : "UPSERT";
        if (!properties.isEnabled()) {
            if ("UPSERT".equals(op)) {
                return;
            }
            boolean previouslyIndexed = "INDEXED".equals(entry.getEmbeddingStatus()) || entry.getIndexedAt() != null;
            if (!previouslyIndexed) {
                return;
            }
        } else if ("UPSERT".equals(op)) {
            if (!accessPolicy.isOrgAllowlisted(entry.getOrgRefId())) {
                return;
            }
        } else {
            boolean previouslyIndexed = "INDEXED".equals(entry.getEmbeddingStatus()) || entry.getIndexedAt() != null;
            if (!previouslyIndexed && !accessPolicy.isOrgAllowlisted(entry.getOrgRefId())) {
                return;
            }
        }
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
        refreshOutboxBacklogMetrics();
    }

    /**
     * Drains due outbox rows into Qdrant WITHOUT holding a PostgreSQL transaction open
     * across external HTTP embedding or Qdrant calls. Recovers expired PROCESSING leases,
     * claims with FOR UPDATE SKIP LOCKED + claim_generation fencing, and rejects stale
     * finalizations if a worker's lease expired before completion.
     */
    public int processPendingOutboxBatch() {
        if (!properties.isEnabled() || !vectorStore.isConfigured()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int batchSize = Math.max(1, Math.min(properties.getOutboxBatchSize(), 100));
        int maxAttempts = Math.max(1, properties.getOutboxMaxAttempts());
        long leaseDurationMs = Math.max(1_000L, properties.getOutboxLeaseDurationMs());
        List<MemoryVectorOutboxEntry> due = claimDueOutbox(maxAttempts, now, batchSize, resolveWorkerId(), now + leaseDurationMs);
        int processed = 0;

        for (MemoryVectorOutboxEntry item : due) {
            String pointId = QdrantVectorStore.stablePointId(item.getMemoryId());
            long claimGen = item.getClaimGeneration() != null ? item.getClaimGeneration() : 0L;
            try {
                if ("DELETE".equals(item.getOperation())) {
                    long qStart = System.nanoTime();
                    vectorStore.deletePoint(pointId);
                    recordQdrant("delete", qStart);
                    boolean finalized = finalizeCompletedFenced(item, claimGen, System.currentTimeMillis());
                    if (finalized) {
                        if (memoryMetrics != null) {
                            memoryMetrics.recordIndexOutbox("completed", "delete");
                        }
                        processed++;
                    }
                    continue;
                }

                MemoryEntry entry = memoryRepository.findByIdAndUserId(item.getMemoryId(), item.getUserId()).orElse(null);
                if (entry == null || (entry.getExpiresAt() != null && entry.getExpiresAt() <= now)) {
                    // Authoritative row deleted or expired -> clean orphan vector idempotently.
                    long qStart = System.nanoTime();
                    vectorStore.deletePoint(pointId);
                    recordQdrant("orphan_delete", qStart);
                    boolean finalized = finalizeCompletedFenced(item, claimGen, System.currentTimeMillis());
                    if (finalized) {
                        if (memoryMetrics != null) {
                            memoryMetrics.recordIndexOutbox("orphan_cleaned", "delete");
                        }
                        processed++;
                    }
                    continue;
                }

                var workerDecision = accessPolicy.evaluateWorkerUpsert(
                        item.getUserId(), entry.getOrgRefId(), item.getOrgRefId(), ownershipVerifier);
                if (!workerDecision.allowed()) {
                    recordSemanticAuthDenial("index");
                    finalizeFailedFenced(
                            item,
                            claimGen,
                            System.currentTimeMillis(),
                            "Organization not eligible for semantic indexing",
                            false,
                            maxAttempts
                    );
                    continue;
                }

                if (!embeddingProvider.isAvailable()) {
                    finalizeFailedFenced(item, claimGen, System.currentTimeMillis(), "Embedding provider unavailable", false, maxAttempts);
                    continue;
                }

                // External HTTP calls run OUTSIDE any open PostgreSQL transaction.
                long eStart = System.nanoTime();
                float[] vector = embeddingProvider.embedPassage(buildIndexText(entry));
                recordEmbedding("index", eStart, null);

                long qEnsureStart = System.nanoTime();
                vectorStore.ensureCollection(vector.length, properties.getDistance());
                Map<String, Object> payload = buildNonSecretPayload(
                        entry, item.getContentHash(), embeddingProvider.modelName());
                vectorStore.upsertPoint(new VectorStore.VectorPoint(pointId, entry.getId(), vector, payload));
                recordQdrant("upsert", qEnsureStart);

                long doneAt = System.currentTimeMillis();
                boolean finalized = finalizeUpsertSuccessFenced(item, entry, claimGen, doneAt);
                if (finalized) {
                    if (memoryMetrics != null) {
                        memoryMetrics.recordIndexOutbox("completed", "upsert");
                    }
                    processed++;
                }
            } catch (EmbeddingException ex) {
                recordEmbedding("index", -1L, ex.getCategory().name().toLowerCase(Locale.ROOT));
                finalizeFailedFenced(item, claimGen, System.currentTimeMillis(), sanitizeError(ex.getMessage()), ex.isRetryable(), maxAttempts);
            } catch (Exception ex) {
                recordQdrantError("upsert", classifyQdrantError(ex));
                finalizeFailedFenced(item, claimGen, System.currentTimeMillis(), sanitizeError(ex.getClass().getSimpleName()), true, maxAttempts);
            }
        }
        refreshOutboxBacklogMetrics();
        return processed;
    }

    private List<MemoryVectorOutboxEntry> claimDueOutbox(
            int maxAttempts, long now, int batchSize, String workerId, long leaseExpiresAt
    ) {
        if (transactionManager != null) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            List<MemoryVectorOutboxEntry> claimed = tx.execute(status -> {
                int recovered = outboxRepository.recoverExpiredLeases(now);
                if (recovered > 0 && memoryMetrics != null) {
                    memoryMetrics.recordExpiredLeasesRecovered(recovered);
                }
                return outboxRepository.claimDueBatch(maxAttempts, now, batchSize, workerId, leaseExpiresAt);
            });
            return claimed != null ? claimed : List.of();
        }
        return outboxRepository.findDueBatch(maxAttempts, now, PageRequest.of(0, batchSize));
    }

    private boolean finalizeCompletedFenced(MemoryVectorOutboxEntry item, long claimGen, long now) {
        if (transactionManager == null) {
            markCompleted(item, now);
            return true;
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        Integer updated = tx.execute(status -> outboxRepository.finalizeCompleted(item.getId(), claimGen, now));
        if (updated == null || updated == 0) {
            rejectStaleFinalization(item, claimGen);
            return false;
        }
        item.setStatus("COMPLETED");
        item.setLastError(null);
        item.setClaimedBy(null);
        item.setClaimedAt(null);
        item.setLeaseExpiresAt(null);
        item.setUpdatedAt(now);
        return true;
    }

    private boolean finalizeUpsertSuccessFenced(
            MemoryVectorOutboxEntry item, MemoryEntry entry, long claimGen, long now
    ) {
        if (transactionManager == null) {
            entry.setEmbeddingStatus("INDEXED");
            entry.setEmbeddingModel(embeddingProvider.modelName());
            entry.setContentHash(item.getContentHash());
            entry.setLastIndexError(null);
            entry.setIndexedAt(now);
            memoryRepository.save(entry);
            markCompleted(item, now);
            return true;
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        Integer updated = tx.execute(status -> {
            int count = outboxRepository.finalizeCompleted(item.getId(), claimGen, now);
            if (count == 0) {
                return 0;
            }
            entry.setEmbeddingStatus("INDEXED");
            entry.setEmbeddingModel(embeddingProvider.modelName());
            entry.setContentHash(item.getContentHash());
            entry.setLastIndexError(null);
            entry.setIndexedAt(now);
            memoryRepository.save(entry);
            return count;
        });
        if (updated == null || updated == 0) {
            rejectStaleFinalization(item, claimGen);
            return false;
        }
        item.setStatus("COMPLETED");
        item.setLastError(null);
        item.setClaimedBy(null);
        item.setClaimedAt(null);
        item.setLeaseExpiresAt(null);
        item.setUpdatedAt(now);
        return true;
    }

    private void finalizeFailedFenced(
            MemoryVectorOutboxEntry item, long claimGen, long now, String error, boolean retryable, int maxAttempts
    ) {
        int nextAttempts = (item.getAttempts() != null ? item.getAttempts() : 0) + 1;
        FailureClassification classification;
        if (!retryable) {
            classification = FailureClassification.NON_RETRYABLE;
        } else if (nextAttempts >= maxAttempts) {
            classification = FailureClassification.TERMINAL;
        } else {
            classification = FailureClassification.RETRYABLE;
        }

        if (transactionManager == null) {
            scheduleRetry(item, now, error, retryable, maxAttempts);
            return;
        }
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        if (classification != FailureClassification.RETRYABLE) {
            String safeError = sanitizeError(error);
            Integer updated = tx.execute(status ->
                    outboxRepository.finalizeDeadLetter(item.getId(), claimGen, classification.name(), safeError, now));
            if (updated == null || updated == 0) {
                rejectStaleFinalization(item, claimGen);
                return;
            }
            item.setAttempts(nextAttempts);
            item.setStatus("DEAD_LETTER");
            item.setFailureClassification(classification.name());
            item.setDeadLetteredAt(now);
            item.setLastError(safeError);
            item.setClaimedBy(null);
            item.setClaimedAt(null);
            item.setLeaseExpiresAt(null);
            item.setUpdatedAt(now);
            if (memoryMetrics != null) {
                memoryMetrics.recordIndexOutbox("dead_letter", item.getOperation().toLowerCase(Locale.ROOT));
            }
            return;
        }

        long delay = Math.min(MAX_RETRY_BACKOFF_MS, BASE_RETRY_BACKOFF_MS * (1L << Math.min(nextAttempts, 6)));
        long nextAttemptAt = now + delay;
        String safeError = sanitizeError(error);
        Integer updated = tx.execute(status ->
                outboxRepository.finalizeFailed(item.getId(), claimGen, nextAttemptAt, safeError, now));
        if (updated == null || updated == 0) {
            rejectStaleFinalization(item, claimGen);
            return;
        }
        item.setAttempts(nextAttempts);
        item.setStatus("FAILED");
        item.setFailureClassification(FailureClassification.RETRYABLE.name());
        item.setLastError(safeError);
        item.setNextAttemptAt(nextAttemptAt);
        item.setClaimedBy(null);
        item.setClaimedAt(null);
        item.setLeaseExpiresAt(null);
        item.setUpdatedAt(now);
        if (memoryMetrics != null) {
            memoryMetrics.recordIndexOutbox("failed", item.getOperation().toLowerCase(Locale.ROOT));
            memoryMetrics.recordIndexRetry();
        }
    }

    private void rejectStaleFinalization(MemoryVectorOutboxEntry item, long claimGen) {
        log.warn("Rejected stale outbox finalization: outboxId={}, claimGeneration={}, workerId={}",
                item.getId(), claimGen, resolveWorkerId());
        if (memoryMetrics != null) {
            memoryMetrics.recordStaleFinalizationRejected();
        }
    }

    /**
     * Tenant-isolated semantic search with Qdrant-level filtering AND authoritative
     * PostgreSQL post-verification (protects against async deletion/expiry race windows).
     */
    @Transactional(readOnly = true)
    public SemanticSearchResponse search(SemanticSearchRequest request) {
        return searchForUser(MemoryUserContext.getUserId(), request, MemoryUserContext.getBearerToken());
    }

    @Transactional(readOnly = true)
    public SemanticSearchResponse searchForUser(Long userId, SemanticSearchRequest request, String bearerToken) {
        long searchStart = System.nanoTime();
        if (userId == null || userId <= 0) {
            recordSemanticAuthDenial("search");
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (request == null || request.query() == null || request.query().isBlank()) {
            throw new MemoryValidationException("Semantic search query is required");
        }
        if (!properties.isEnabled() || !embeddingProvider.isAvailable() || !vectorStore.isConfigured()) {
            recordSemanticSearch(System.nanoTime() - searchStart, "unavailable");
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Semantic memory search unavailable: live embedding provider or Qdrant is not configured");
        }
        Long authorizedOrgRefId;
        try {
            authorizedOrgRefId = accessPolicy.requireAllowed(
                    SemanticMemoryOrganizationAccessPolicy.Operation.SEARCH,
                    userId,
                    null,
                    request.orgRefId(),
                    bearerToken,
                    ownershipVerifier
            );
        } catch (UnauthorizedException ex) {
            recordSemanticAuthDenial("search");
            throw ex;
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
            queryVec = embeddingProvider.embedQuery(request.query().trim());
            recordEmbedding("search", eStart, null);
        } catch (EmbeddingException ex) {
            recordEmbedding("search", eStart, ex.getCategory().name().toLowerCase(Locale.ROOT));
            recordSemanticSearch(System.nanoTime() - searchStart, ex.getCategory().name().toLowerCase(Locale.ROOT));
            throw ex;
        }

        VectorStore.VectorSearchFilter filter = new VectorStore.VectorSearchFilter(
                userId,
                authorizedOrgRefId,
                request.scope() != null ? request.scope().name() : null,
                request.scopeKey(),
                request.missionId(),
                request.sourceAgentKey(),
                request.tags(),
                now
        );

        long qStart = System.nanoTime();
        List<VectorStore.VectorSearchHit> hits;
        try {
            hits = vectorStore.search(queryVec, filter, topK, minScore);
            recordQdrant("search", qStart);
        } catch (RuntimeException ex) {
            recordQdrantError("search", classifyQdrantError(ex));
            recordSemanticSearch(System.nanoTime() - searchStart, "qdrant_error");
            throw ex;
        }

        String activeModel = embeddingProvider.modelName();
        String requestedMissionId = (request.missionId() != null && !request.missionId().isBlank())
                ? request.missionId().trim() : null;
        String queryLower = request.query().trim().toLowerCase(Locale.ROOT);
        List<SemanticSearchResultItem> verified = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();

        for (VectorStore.VectorSearchHit hit : hits) {
            if (!seenIds.add(hit.memoryId())) {
                continue;
            }
            // Authoritative PostgreSQL re-verification: enforces ownership, orgRefId, allowlist, expiry, and deletion.
            MemoryEntry entry = memoryRepository.findByIdAndUserId(hit.memoryId(), userId).orElse(null);
            if (entry == null) {
                continue;
            }
            if (!Objects.equals(authorizedOrgRefId, entry.getOrgRefId())
                    || !accessPolicy.isOrgAllowlisted(entry.getOrgRefId())) {
                continue;
            }
            if (entry.getExpiresAt() != null && entry.getExpiresAt() <= now) {
                continue;
            }
            if (request.scope() != null && entry.getScope() != request.scope()) {
                continue;
            }
            // Reject incompatible embedding models to prevent silent cross-model vector mixing.
            if (activeModel != null && !activeModel.isBlank()) {
                if (entry.getEmbeddingModel() != null && !entry.getEmbeddingModel().isBlank()
                        && !activeModel.equals(entry.getEmbeddingModel())) {
                    continue;
                }
                Object payloadModel = hit.payload() != null ? hit.payload().get("embeddingModel") : null;
                if (payloadModel != null && !String.valueOf(payloadModel).isBlank()
                        && !activeModel.equals(String.valueOf(payloadModel))) {
                    continue;
                }
            }
            // Authoritative missionId post-verification (never trust Qdrant metadata alone).
            if (requestedMissionId != null
                    && !requestedMissionId.equals(extractAuthoritativeMissionId(entry))) {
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
        recordSemanticSearch(System.nanoTime() - searchStart, null);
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

    /**
     * Tenant- and organization-scoped status for authenticated callers.
     * Never exposes other organizations' or global outbox counts.
     */
    @Transactional(readOnly = true)
    public SemanticIndexStatusResponse getStatusForCurrentUser(String orgKey, Long assertedOrgRefId) {
        Long userId = MemoryUserContext.getUserId();
        String bearerToken = MemoryUserContext.getBearerToken();
        Long authorizedOrgRefId = requireAuthorizedOrgRefId(userId, orgKey, assertedOrgRefId, bearerToken);
        return new SemanticIndexStatusResponse(
                properties.isEnabled() && accessPolicy.isOrgAllowlisted(authorizedOrgRefId),
                embeddingProvider.isAvailable(),
                embeddingProvider.providerName(),
                embeddingProvider.modelName(),
                embeddingProvider.dimensions(),
                vectorStore.healthCheck(),
                properties.getCollectionName(),
                outboxRepository.countByUserIdAndOrgRefIdAndStatus(userId, authorizedOrgRefId, "PENDING"),
                outboxRepository.countByUserIdAndOrgRefIdAndStatus(userId, authorizedOrgRefId, "PROCESSING"),
                outboxRepository.countByUserIdAndOrgRefIdAndStatus(userId, authorizedOrgRefId, "FAILED"),
                outboxRepository.countByUserIdAndOrgRefIdAndStatus(userId, authorizedOrgRefId, "DEAD_LETTER"),
                outboxRepository.countByUserIdAndOrgRefIdAndStatus(userId, authorizedOrgRefId, "COMPLETED"),
                authorizedOrgRefId
        );
    }

    /**
     * Global operational status for internal service-authenticated operators only.
     */
    @Transactional(readOnly = true)
    public SemanticIndexStatusResponse getGlobalStatus() {
        return new SemanticIndexStatusResponse(
                properties.isEnabled(),
                embeddingProvider.isAvailable(),
                embeddingProvider.providerName(),
                embeddingProvider.modelName(),
                embeddingProvider.dimensions(),
                vectorStore.healthCheck(),
                properties.getCollectionName(),
                outboxRepository.countByStatus("PENDING"),
                outboxRepository.countByStatus("PROCESSING"),
                outboxRepository.countByStatus("FAILED"),
                outboxRepository.countByStatus("DEAD_LETTER"),
                outboxRepository.countByStatus("COMPLETED"),
                null
        );
    }

    /** Retained for internal/operator callers; user-facing endpoints MUST call {@link #getStatusForCurrentUser}. */
    @Transactional(readOnly = true)
    public SemanticIndexStatusResponse getStatus() {
        return getGlobalStatus();
    }

    @Transactional
    public ReindexResponse reindexCurrentUser(Long orgRefId) {
        return reindexCurrentUser(null, orgRefId);
    }

    /**
     * Organization-authorized reindex over authoritative active PostgreSQL rows.
     * Fails closed if ownership verification is unavailable, org is missing/ambiguous,
     * org is suspended, or caller membership is revoked.
     */
    @Transactional
    public ReindexResponse reindexCurrentUser(String orgKey, Long assertedOrgRefId) {
        Long userId = MemoryUserContext.getUserId();
        String bearerToken = MemoryUserContext.getBearerToken();
        Long authorizedOrgRefId;
        try {
            authorizedOrgRefId = accessPolicy.requireAllowed(
                    SemanticMemoryOrganizationAccessPolicy.Operation.REINDEX,
                    userId,
                    orgKey,
                    assertedOrgRefId,
                    bearerToken,
                    ownershipVerifier
            );
        } catch (UnauthorizedException ex) {
            recordSemanticAuthDenial("reindex");
            throw ex;
        }
        long now = System.currentTimeMillis();
        int queued = 0;
        for (int pageNum = 0; pageNum < REINDEX_MAX_PAGES; pageNum++) {
            var page = memoryRepository.findActiveByUserIdAndOrgRefId(
                    userId, authorizedOrgRefId, now, PageRequest.of(pageNum, REINDEX_PAGE_SIZE));
            if (page == null || page.isEmpty()) {
                break;
            }
            for (MemoryEntry entry : page.getContent()) {
                if (!Objects.equals(entry.getUserId(), userId)
                        || !Objects.equals(entry.getOrgRefId(), authorizedOrgRefId)) {
                    continue;
                }
                enqueueIndexOperation(entry, "UPSERT");
                queued++;
            }
            if (!page.hasNext()) {
                break;
            }
        }
        log.info("Queued semantic reindex: userId={}, orgRefId={}, queuedCount={}",
                userId, authorizedOrgRefId, queued);
        return new ReindexResponse(queued);
    }

    /**
     * Authorized replay of a terminal DEAD_LETTER outbox entry scoped strictly to tenant and org.
     * Increments claim_generation to fence prior stale workers.
     */
    @Transactional
    public boolean replayDeadLetterForCurrentUser(long outboxId, String orgKey, Long assertedOrgRefId) {
        Long userId = MemoryUserContext.getUserId();
        String bearerToken = MemoryUserContext.getBearerToken();
        Long authorizedOrgRefId;
        try {
            authorizedOrgRefId = accessPolicy.requireAllowed(
                    SemanticMemoryOrganizationAccessPolicy.Operation.REPLAY_DEAD_LETTER,
                    userId,
                    orgKey,
                    assertedOrgRefId,
                    bearerToken,
                    ownershipVerifier
            );
        } catch (UnauthorizedException ex) {
            recordSemanticAuthDenial("replay");
            throw ex;
        }
        int updated = outboxRepository.replayDeadLetter(outboxId, userId, authorizedOrgRefId, System.currentTimeMillis());
        if (updated > 0) {
            log.info("Replayed dead-letter outbox entry: outboxId={}, userId={}, orgRefId={}",
                    outboxId, userId, authorizedOrgRefId);
            if (memoryMetrics != null) {
                memoryMetrics.recordIndexOutbox("replayed", "other");
            }
            refreshOutboxBacklogMetrics();
            return true;
        }
        return false;
    }

    private Long requireAuthorizedOrgRefId(Long userId, String orgKey, Long assertedOrgRefId, String bearerToken) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (ownershipVerifier == null) {
            throw new UnauthorizedException("Organization verification unavailable (fail closed)");
        }
        String normalizedOrgKey = (orgKey == null || orgKey.isBlank()) ? null : orgKey.trim();
        Long resolved = ownershipVerifier.resolveAuthorizedOrgRefId(userId, normalizedOrgKey, assertedOrgRefId, bearerToken);
        if (resolved == null || resolved <= 0) {
            throw new UnauthorizedException("Explicit authorized organization context is required");
        }
        return resolved;
    }

    /**
     * Strictly non-secret metadata payload stored in Qdrant. Raw memory JSON is never duplicated into Qdrant.
     */
    static Map<String, Object> buildNonSecretPayload(MemoryEntry entry, String contentHash) {
        return buildNonSecretPayload(entry, contentHash, entry != null ? entry.getEmbeddingModel() : null);
    }

    /**
     * Strictly non-secret metadata payload stored in Qdrant. Raw memory JSON is never duplicated into Qdrant.
     * Adds authoritative {@code embeddingModel} and optional {@code missionId} (derived from PG tags).
     */
    static Map<String, Object> buildNonSecretPayload(MemoryEntry entry, String contentHash, String embeddingModel) {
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
        String missionId = extractAuthoritativeMissionId(entry);
        if (missionId != null) {
            p.put("missionId", missionId);
        }
        String model = (embeddingModel != null && !embeddingModel.isBlank())
                ? embeddingModel.trim()
                : (entry.getEmbeddingModel() != null && !entry.getEmbeddingModel().isBlank()
                        ? entry.getEmbeddingModel().trim() : null);
        if (model != null) {
            p.put("embeddingModel", model);
        }
        p.put("createdAt", entry.getCreatedAt() != null ? entry.getCreatedAt() : 0L);
        p.put("expiresAt", entry.getExpiresAt() != null ? entry.getExpiresAt() : 0L);
        if (contentHash != null) {
            p.put("contentHash", contentHash);
        }
        p.put("tags", parseJsonList(entry.getTagsJson()));
        return p;
    }

    static String extractAuthoritativeMissionId(MemoryEntry entry) {
        if (entry == null) {
            return null;
        }
        for (String tag : parseJsonList(entry.getTagsJson())) {
            if (tag != null && tag.startsWith("mission.") && tag.length() > "mission.".length()) {
                return tag.substring("mission.".length()).trim();
            }
        }
        return null;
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

    private void scheduleRetry(MemoryVectorOutboxEntry item, long now, String error, boolean retryable, int maxAttempts) {
        int nextAttempts = (item.getAttempts() != null ? item.getAttempts() : 0) + 1;
        String safeError = sanitizeError(error);
        item.setAttempts(nextAttempts);
        item.setLastError(safeError);
        item.setUpdatedAt(now);
        if (!retryable) {
            item.setStatus("DEAD_LETTER");
            item.setFailureClassification(FailureClassification.NON_RETRYABLE.name());
            item.setDeadLetteredAt(now);
            outboxRepository.save(item);
            if (memoryMetrics != null) {
                memoryMetrics.recordIndexOutbox("dead_letter", item.getOperation().toLowerCase(Locale.ROOT));
            }
            return;
        }
        if (nextAttempts >= maxAttempts) {
            item.setStatus("DEAD_LETTER");
            item.setFailureClassification(FailureClassification.TERMINAL.name());
            item.setDeadLetteredAt(now);
            outboxRepository.save(item);
            if (memoryMetrics != null) {
                memoryMetrics.recordIndexOutbox("dead_letter", item.getOperation().toLowerCase(Locale.ROOT));
            }
            return;
        }
        item.setStatus("FAILED");
        item.setFailureClassification(FailureClassification.RETRYABLE.name());
        long delay = Math.min(MAX_RETRY_BACKOFF_MS, BASE_RETRY_BACKOFF_MS * (1L << Math.min(nextAttempts, 6)));
        item.setNextAttemptAt(now + delay);
        outboxRepository.save(item);
        if (memoryMetrics != null) {
            memoryMetrics.recordIndexOutbox("failed", item.getOperation().toLowerCase(Locale.ROOT));
            memoryMetrics.recordIndexRetry();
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

    private void recordQdrantError(String op, String category) {
        if (memoryMetrics != null) {
            memoryMetrics.recordQdrantError(op, category);
        }
    }

    private void recordSemanticSearch(long durationNanos, String errorCategory) {
        if (memoryMetrics != null) {
            memoryMetrics.recordSemanticSearch(durationNanos, errorCategory);
        }
    }

    private void recordSemanticAuthDenial(String op) {
        if (memoryMetrics != null) {
            memoryMetrics.recordSemanticAuthDenial(op);
        }
    }

    private void refreshOutboxBacklogMetrics() {
        if (memoryMetrics == null) {
            return;
        }
        try {
            long pending = outboxRepository.countByStatus("PENDING");
            long deadLetter = outboxRepository.countByStatus("DEAD_LETTER");
            Long oldest = outboxRepository.findOldestPendingCreatedAt();
            long ageSeconds = (oldest != null && oldest > 0)
                    ? Math.max(0L, (System.currentTimeMillis() - oldest) / 1000L)
                    : 0L;
            memoryMetrics.updateOutboxBacklog(pending, deadLetter, ageSeconds);
        } catch (Exception ignored) {
            // Never disrupt outbox processing due to gauge refresh failure.
        }
    }

    private static String classifyQdrantError(Exception ex) {
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("401") || msg.contains("403")) return "auth";
        if (msg.contains("timeout")) return "timeout";
        if (msg.contains("mismatch")) return "schema_mismatch";
        if (msg.contains("transport")) return "transport";
        if (msg.contains("http ")) return "http_error";
        return "other";
    }

    private static String sanitizeError(String msg) {
        if (msg == null) return "error";
        String redacted = ERROR_SECRET_PATTERN.matcher(msg).replaceAll("[REDACTED]");
        return redacted.length() > 240 ? redacted.substring(0, 240) : redacted;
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
