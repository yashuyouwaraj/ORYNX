package com.orynx.memory.semantic;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Component
@ConfigurationProperties(prefix = "orynx.memory.semantic")
@Getter
@Setter
public class SemanticMemoryProperties {

    private static final Set<String> ALLOWED_DISTANCES = Set.of("cosine", "dot", "euclid");
    private static final Pattern CANONICAL_ORG_ID_PATTERN = Pattern.compile("^[1-9][0-9]{0,18}$");

    /** Master flag; disabled by default until Qdrant and a live embedding provider are configured. */
    private boolean enabled = false;

    /** Background outbox indexer polling flag. */
    private boolean indexerEnabled = false;

    /**
     * Immutable server-side allowlist of canonical numeric organization IDs eligible for
     * semantic memory. Empty by default (fail-closed: no organization is enabled).
     */
    private List<String> allowedOrgRefIds = List.of();
    private volatile Set<Long> parsedAllowedOrgRefIds = Set.of();
    private volatile boolean allowlistFrozen = false;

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

    public List<String> getAllowedOrgRefIds() {
        return allowedOrgRefIds;
    }

    public void setAllowedOrgRefIds(List<String> raw) {
        if (allowlistFrozen) {
            throw new IllegalStateException("orynx.memory.semantic.allowed-org-ref-ids is immutable after startup");
        }
        if (raw == null || raw.isEmpty()) {
            this.allowedOrgRefIds = List.of();
            this.parsedAllowedOrgRefIds = Set.of();
            return;
        }
        this.allowedOrgRefIds = Collections.unmodifiableList(new ArrayList<>(raw));
        this.parsedAllowedOrgRefIds = parseAndValidateAllowedOrgRefIds(this.allowedOrgRefIds);
    }

    public Set<Long> getAllowedOrgRefIdSet() {
        if (allowlistFrozen) {
            return parsedAllowedOrgRefIds;
        }
        return parseAndValidateAllowedOrgRefIds(this.allowedOrgRefIds);
    }

    public static Set<Long> parseAndValidateAllowedOrgRefIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<Long> parsed = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null) {
                throw new IllegalStateException(
                        "orynx.memory.semantic.allowed-org-ref-ids must not contain null entries");
            }
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalStateException(
                        "orynx.memory.semantic.allowed-org-ref-ids must not contain blank entries");
            }
            if (!CANONICAL_ORG_ID_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalStateException(
                        "orynx.memory.semantic.allowed-org-ref-ids contains invalid organization ID");
            }
            final long id;
            try {
                id = Long.parseLong(trimmed);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException(
                        "orynx.memory.semantic.allowed-org-ref-ids contains out-of-range organization ID");
            }
            if (id <= 0) {
                throw new IllegalStateException(
                        "orynx.memory.semantic.allowed-org-ref-ids must contain positive organization IDs");
            }
            parsed.add(id);
        }
        return Set.copyOf(parsed);
    }

    @PostConstruct
    public void validateConfiguration() {
        this.parsedAllowedOrgRefIds = parseAndValidateAllowedOrgRefIds(this.allowedOrgRefIds);
        this.allowlistFrozen = true;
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
