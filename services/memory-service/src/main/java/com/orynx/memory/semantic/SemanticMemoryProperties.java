package com.orynx.memory.semantic;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "orynx.memory.semantic")
@Getter
@Setter
public class SemanticMemoryProperties {

    /** Master flag; disabled by default until Qdrant and a live embedding provider are configured. */
    private boolean enabled = false;

    /** Background outbox indexer polling flag. */
    private boolean indexerEnabled = false;

    private String qdrantUrl = "http://qdrant:6333";
    private String qdrantApiKey = "";
    private String collectionName = "orynx_memories";
    private String distance = "Cosine";
    private int qdrantTimeoutMs = 5_000;

    /** Provider identifier: "none" (default/deferred) or "nvidia" (OpenAI-compatible /embeddings). */
    private String embeddingProvider = "none";
    private String embeddingBaseUrl = "https://integrate.api.nvidia.com/v1";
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
}
