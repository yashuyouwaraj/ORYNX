package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryScope;
import java.util.List;
import java.util.Map;

public final class SemanticMemoryDtos {

    private SemanticMemoryDtos() {}

    public record SemanticSearchRequest(
            String query,
            Long orgRefId,
            MemoryScope scope,
            String scopeKey,
            String missionId,
            String sourceAgentKey,
            List<String> tags,
            Integer topK,
            Double minScore,
            Boolean hybridRanking
    ) {}

    public record SemanticSearchResultItem(
            Long memoryId,
            MemoryScope scope,
            String scopeKey,
            String memoryKey,
            Long orgRefId,
            String sourceAgentKey,
            Long sourceExecutionId,
            List<String> tags,
            Map<String, Object> value,
            double vectorScore,
            double finalScore,
            String embeddingModel,
            Long updatedAt,
            Long expiresAt
    ) {}

    public record SemanticSearchResponse(
            boolean semanticAvailable,
            String embeddingProvider,
            String embeddingModel,
            boolean hybridRanking,
            int totalCandidates,
            List<SemanticSearchResultItem> results,
            String message
    ) {}

    public record SemanticIndexStatusResponse(
            boolean semanticEnabled,
            boolean embeddingProviderAvailable,
            String embeddingProvider,
            String embeddingModel,
            int vectorDimensions,
            boolean qdrantHealthy,
            String collectionName,
            long outboxPending,
            long outboxProcessing,
            long outboxFailed,
            long outboxDeadLetter,
            long outboxCompleted,
            Long scopedOrgRefId
    ) {
        public SemanticIndexStatusResponse(
                boolean semanticEnabled,
                boolean embeddingProviderAvailable,
                String embeddingProvider,
                String embeddingModel,
                int vectorDimensions,
                boolean qdrantHealthy,
                String collectionName,
                long outboxPending,
                long outboxProcessing,
                long outboxFailed,
                long outboxCompleted
        ) {
            this(semanticEnabled, embeddingProviderAvailable, embeddingProvider, embeddingModel,
                    vectorDimensions, qdrantHealthy, collectionName, outboxPending, outboxProcessing,
                    outboxFailed, 0L, outboxCompleted, null);
        }

        public SemanticIndexStatusResponse(
                boolean semanticEnabled,
                boolean embeddingProviderAvailable,
                String embeddingProvider,
                String embeddingModel,
                int vectorDimensions,
                boolean qdrantHealthy,
                String collectionName,
                long outboxPending,
                long outboxFailed,
                long outboxCompleted
        ) {
            this(semanticEnabled, embeddingProviderAvailable, embeddingProvider, embeddingModel,
                    vectorDimensions, qdrantHealthy, collectionName, outboxPending, 0L, outboxFailed, 0L,
                    outboxCompleted, null);
        }
    }

    public record ReindexResponse(int queuedCount) {}

    public record InternalSemanticSearchRequest(
            Long userId,
            SemanticSearchRequest search
    ) {}
}
