package com.orynx.memory.semantic;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

@Component
@ConfigurationProperties(prefix = "orynx.memory.semantic")
@Getter
@Setter
public class SemanticMemoryProperties {

    private static final Set<String> ALLOWED_DISTANCES = Set.of("cosine", "dot", "euclid");

    /** Master flag; disabled by default until Qdrant and a live embedding provider are configured. */
    private boolean enabled = false;

    /** Background outbox indexer polling flag. */
    private boolean indexerEnabled = false;

    private String qdrantUrl = "http://qdrant:6333";
    private String qdrantApiKey = "";
    private String collectionName = "orynx_memories";
    private String distance = "Cosine";
    private int qdrantTimeoutMs = 5_000;

    /** Provider identifier: "none" (default/deferred), "local", or "nvidia" (OpenAI-compatible /embeddings). */
    private String embeddingProvider = "none";
    private String embeddingBaseUrl = "https://integrate.api.nvidia.com/v1";
    /** Explicit comma-separated canonical origins (scheme://host:port) trusted for local X-Service-Auth. */
    private String embeddingLocalAllowedOrigins = "http://local-embedding-service:8087";
    private String embeddingApiKey = "";
    private String embeddingModel = "";
    /** 0 = unset until an embedding provider/model is explicitly chosen. */
    private int vectorDimensions = 0;
    private int embeddingTimeoutMs = 10_000;
    private int embeddingMaxRetries = 2;
    private int embeddingMaxInputChars = 8_000;

    private int defaultTopK = 10;
    private int maxTopK = 50;
    private double minScore = 0.25;

    private int outboxBatchSize = 20;
    private int outboxMaxAttempts = 5;
    private long outboxPollIntervalMs = 5_000L;
    private long outboxLeaseDurationMs = 60_000L;
    private String workerId = "";

    @PostConstruct
    public void validateConfiguration() {
        if (!enabled && !indexerEnabled) {
            return;
        }
        if (indexerEnabled && !enabled) {
            throw new IllegalStateException(
                    "orynx.memory.semantic.indexer-enabled=true requires orynx.memory.semantic.enabled=true");
        }
        validateHttpUrl("orynx.memory.semantic.qdrant-url", qdrantUrl);
        if (qdrantApiKey == null || qdrantApiKey.isBlank()) {
            throw new IllegalStateException("QDRANT_API_KEY is required when semantic memory is enabled");
        }
        if (collectionName == null || collectionName.isBlank()) {
            throw new IllegalStateException("orynx.memory.semantic.collection-name is required when semantic memory is enabled");
        }
        if (distance == null || !ALLOWED_DISTANCES.contains(distance.trim().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("orynx.memory.semantic.distance must be one of Cosine, Dot, Euclid");
        }
        String prov = embeddingProvider == null ? "" : embeddingProvider.trim().toLowerCase(Locale.ROOT);
        if ("nvidia".equals(prov)) {
            validateHttpUrl("orynx.memory.semantic.embedding-base-url", embeddingBaseUrl);
            if (embeddingApiKey == null || embeddingApiKey.isBlank()) {
                throw new IllegalStateException("ORYNX_EMBED_API_KEY is required when embeddingProvider=nvidia");
            }
            if (embeddingModel == null || embeddingModel.isBlank()) {
                throw new IllegalStateException("ORYNX_EMBED_MODEL is required when embeddingProvider=nvidia");
            }
            if (vectorDimensions <= 0) {
                throw new IllegalStateException("ORYNX_EMBED_DIMENSIONS must be > 0 when embeddingProvider=nvidia");
            }
        } else if ("local".equals(prov)) {
            validateHttpUrl("orynx.memory.semantic.embedding-base-url", embeddingBaseUrl);
            try {
                LocalEmbeddingProvider.validateTrustedEndpoint(embeddingBaseUrl, embeddingLocalAllowedOrigins);
            } catch (EmbeddingException ex) {
                throw new IllegalStateException(ex.getMessage(), ex);
            }
            if (embeddingModel == null || embeddingModel.isBlank()) {
                throw new IllegalStateException("ORYNX_EMBED_MODEL is required when embeddingProvider=local");
            }
            if (vectorDimensions <= 0) {
                throw new IllegalStateException("ORYNX_EMBED_DIMENSIONS must be > 0 when embeddingProvider=local");
            }
        } else if (!"none".equals(prov)) {
            throw new IllegalStateException("Unsupported orynx.memory.semantic.embedding-provider: " + embeddingProvider);
        }
        if (outboxBatchSize < 1 || outboxBatchSize > 100) {
            throw new IllegalStateException("orynx.memory.semantic.outbox-batch-size must be in 1..100");
        }
        if (outboxPollIntervalMs < 500L) {
            throw new IllegalStateException("orynx.memory.semantic.outbox-poll-interval-ms must be >= 500");
        }
        if (outboxLeaseDurationMs < 1_000L) {
            throw new IllegalStateException("orynx.memory.semantic.outbox-lease-duration-ms must be >= 1000");
        }
    }

    private static void validateHttpUrl(String key, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException(key + " is required when semantic memory is enabled");
        }
        URI uri = URI.create(raw.trim());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalStateException(key + " must be a valid http/https URL");
        }
    }
}
