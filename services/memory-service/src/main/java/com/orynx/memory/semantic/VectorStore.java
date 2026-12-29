package com.orynx.memory.semantic;

import java.util.List;
import java.util.Map;

/**
 * Vector store abstraction backed by Qdrant.
 * Qdrant stores embeddings and non-secret metadata only; PostgreSQL remains authoritative.
 */
public interface VectorStore {

    record VectorPoint(
            String pointId,
            long memoryId,
            float[] vector,
            Map<String, Object> payload
    ) {}

    record VectorSearchFilter(
            long userId,
            Long orgRefId,
            String scope,
            String scopeKey,
            String missionId,
            String sourceAgentKey,
            List<String> requiredTags,
            long nowEpochMs
    ) {}

    record VectorSearchHit(
            String pointId,
            long memoryId,
            double score,
            Map<String, Object> payload
    ) {}

    boolean isConfigured();

    boolean healthCheck();

    void ensureCollection(int dimensions, String distance);

    void upsertPoint(VectorPoint point);

    void deletePoint(String pointId);

    List<VectorSearchHit> search(float[] queryVector, VectorSearchFilter filter, int topK, double minScore);
}
