package com.orynx.memory.semantic;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Lightweight Qdrant REST client using JDK HttpClient (zero extra dependencies).
 * Enforces tenant isolation inside Qdrant's native {@code filter.must} clause BEFORE returning hits.
 * Payload schema strictly excludes raw memory values and secrets.
 */
@Component
@Slf4j
public class QdrantVectorStore implements VectorStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SemanticMemoryProperties properties;
    private final HttpClient httpClient;

    public QdrantVectorStore(SemanticMemoryProperties properties) {
        this.properties = properties;
        int timeoutMs = Math.max(1_000, Math.min(properties.getQdrantTimeoutMs(), 15_000));
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static String stablePointId(long memoryId) {
        return UUID.nameUUIDFromBytes(("orynx-memory:" + memoryId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    @Override
    public boolean isConfigured() {
        return properties.isEnabled() && !safe(properties.getQdrantUrl()).isEmpty()
                && !safe(properties.getCollectionName()).isEmpty();
    }

    @Override
    public boolean healthCheck() {
        if (!isConfigured()) {
            return false;
        }
        try {
            HttpResponse<String> resp = send("GET", "/readyz", null);
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception ex) {
            log.debug("Qdrant readiness check failed: {}", ex.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void ensureCollection(int dimensions, String distance) {
        if (dimensions <= 0) {
            throw new IllegalArgumentException("Vector dimensions must be > 0");
        }
        String dist = (distance == null || distance.isBlank()) ? "Cosine" : distance.trim();
        String path = "/collections/" + collection();
        HttpResponse<String> existing = send("GET", path, null);
        if (existing.statusCode() == 200) {
            validateExistingCollectionSchema(existing.body(), dimensions, dist);
            ensurePayloadIndexes();
            return;
        }
        if (existing.statusCode() != 404) {
            throw new IllegalStateException("Qdrant collection check failed (HTTP " + existing.statusCode() + ")");
        }
        Map<String, Object> body = Map.of(
                "vectors", Map.of("size", dimensions, "distance", dist)
        );
        HttpResponse<String> created = send("PUT", path, body);
        if (created.statusCode() < 200 || created.statusCode() >= 300) {
            throw new IllegalStateException("Qdrant collection creation failed (HTTP " + created.statusCode() + ")");
        }
        ensurePayloadIndexes();
    }

    private void ensurePayloadIndexes() {
        Map<String, String> fields = Map.of(
                "userId", "integer",
                "orgRefId", "integer",
                "scope", "keyword",
                "scopeKey", "keyword",
                "missionId", "keyword",
                "embeddingModel", "keyword",
                "tags", "keyword",
                "expiresAt", "integer"
        );
        for (Map.Entry<String, String> f : fields.entrySet()) {
            try {
                send("PUT", "/collections/" + collection() + "/index?wait=true",
                        Map.of("field_name", f.getKey(), "field_schema", f.getValue()));
            } catch (Exception ex) {
                log.debug("Qdrant payload index creation skipped for {}: {}", f.getKey(), ex.getClass().getSimpleName());
            }
        }
    }

    @Override
    public void upsertPoint(VectorPoint point) {
        if (point == null || point.vector() == null || point.vector().length == 0) {
            throw new IllegalArgumentException("Valid vector point is required");
        }
        Map<String, Object> qdrantPoint = new LinkedHashMap<>();
        qdrantPoint.put("id", point.pointId());
        qdrantPoint.put("vector", point.vector());
        qdrantPoint.put("payload", point.payload() != null ? point.payload() : Map.of());

        Map<String, Object> body = Map.of("points", List.of(qdrantPoint));
        HttpResponse<String> resp = send("PUT", "/collections/" + collection() + "/points?wait=true", body);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Qdrant upsert failed (HTTP " + resp.statusCode() + ")");
        }
    }

    @Override
    public void deletePoint(String pointId) {
        if (pointId == null || pointId.isBlank()) {
            return;
        }
        Map<String, Object> body = Map.of("points", List.of(pointId));
        HttpResponse<String> resp = send("POST", "/collections/" + collection() + "/points/delete?wait=true", body);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Qdrant delete failed (HTTP " + resp.statusCode() + ")");
        }
    }

    @Override
    public List<VectorSearchHit> search(float[] queryVector, VectorSearchFilter filter, int topK, double minScore) {
        if (filter == null || filter.userId() <= 0) {
            throw new IllegalArgumentException("Authenticated userId filter is mandatory for Qdrant search");
        }
        int boundedTopK = Math.max(1, Math.min(topK, properties.getMaxTopK()));

        List<Map<String, Object>> must = new ArrayList<>();
        // Mandatory tenant filter enforced inside Qdrant before returning any candidate.
        must.add(matchClause("userId", filter.userId()));
        if (filter.orgRefId() != null) {
            must.add(matchClause("orgRefId", filter.orgRefId()));
        }
        if (filter.scope() != null && !filter.scope().isBlank()) {
            must.add(matchClause("scope", filter.scope().trim()));
        }
        if (filter.scopeKey() != null && !filter.scopeKey().isBlank()) {
            must.add(matchClause("scopeKey", filter.scopeKey().trim()));
        }
        if (filter.missionId() != null && !filter.missionId().isBlank()) {
            must.add(matchClause("missionId", filter.missionId().trim()));
        }
        if (filter.sourceAgentKey() != null && !filter.sourceAgentKey().isBlank()) {
            must.add(matchClause("sourceAgentKey", filter.sourceAgentKey().trim()));
        }
        if (filter.requiredTags() != null) {
            for (String tag : filter.requiredTags()) {
                if (tag != null && !tag.isBlank()) {
                    must.add(matchClause("tags", tag.trim()));
                }
            }
        }
        // Exclude already-expired vectors at query level (0 = no expiry).
        List<Map<String, Object>> mustNot = List.of(
                Map.of("key", "expiresAt", "range", Map.of("gt", 0L, "lte", filter.nowEpochMs()))
        );

        Map<String, Object> qFilter = new LinkedHashMap<>();
        qFilter.put("must", must);
        qFilter.put("must_not", mustNot);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vector", queryVector);
        body.put("limit", boundedTopK);
        body.put("score_threshold", minScore);
        body.put("with_payload", true);
        body.put("with_vector", false);
        body.put("filter", qFilter);

        HttpResponse<String> resp = send("POST", "/collections/" + collection() + "/points/search", body);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Qdrant search failed (HTTP " + resp.statusCode() + ")");
        }
        return parseSearchHits(resp.body());
    }

    private void validateExistingCollectionSchema(String body, int expectedDims, String expectedDistance) {
        try {
            JsonNode vectors = MAPPER.readTree(body).path("result").path("config").path("params").path("vectors");
            JsonNode sizeNode = vectors.path("size");
            if (sizeNode.isNumber() && sizeNode.asInt() != expectedDims) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.DIMENSION_MISMATCH, false,
                        "Qdrant collection dimension mismatch: expected " + expectedDims + ", got " + sizeNode.asInt()
                                + " (refusing to recreate existing collection)");
            }
            JsonNode distNode = vectors.path("distance");
            if (distNode.isTextual() && !distNode.asText().equalsIgnoreCase(expectedDistance)) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                        "Qdrant collection distance mismatch: expected " + expectedDistance + ", got " + distNode.asText()
                                + " (refusing to recreate existing collection)");
            }
        } catch (EmbeddingException ex) {
            throw ex;
        } catch (Exception ignored) {
            // Leave strict check to upsert/search if schema shape varies across Qdrant versions.
        }
    }

    private List<VectorSearchHit> parseSearchHits(String body) {
        try {
            JsonNode result = MAPPER.readTree(body).path("result");
            if (!result.isArray()) {
                return List.of();
            }
            List<VectorSearchHit> hits = new ArrayList<>();
            for (JsonNode n : result) {
                String id = n.path("id").asText("");
                double score = n.path("score").asDouble(0.0);
                Map<String, Object> payload = n.has("payload") && n.get("payload").isObject()
                        ? MAPPER.convertValue(n.get("payload"), new TypeReference<>() {})
                        : Map.of();
                Object rawMemId = payload.get("memoryId");
                if (rawMemId == null) {
                    continue;
                }
                long memoryId = Long.parseLong(String.valueOf(rawMemId));
                hits.add(new VectorSearchHit(id, memoryId, score, payload));
            }
            return hits;
        } catch (Exception ex) {
            throw new IllegalStateException("Malformed Qdrant search response", ex);
        }
    }

    private HttpResponse<String> send(String method, String path, Object body) {
        String url = normalizeUrl(properties.getQdrantUrl()) + path;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(Math.max(1_000, properties.getQdrantTimeoutMs())));
        String apiKey = safe(properties.getQdrantApiKey());
        if (!apiKey.isEmpty()) {
            builder.header("api-key", apiKey);
        }
        try {
            if (body != null) {
                builder.header("Content-Type", "application/json");
                String json = MAPPER.writeValueAsString(body);
                builder.method(method, HttpRequest.BodyPublishers.ofString(json));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant request interrupted", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Qdrant transport failure", ex);
        }
    }

    private static Map<String, Object> matchClause(String key, Object value) {
        return Map.of("key", key, "match", Map.of("value", value));
    }

    private String collection() {
        return safe(properties.getCollectionName());
    }

    private static String normalizeUrl(String url) {
        String s = safe(url);
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
