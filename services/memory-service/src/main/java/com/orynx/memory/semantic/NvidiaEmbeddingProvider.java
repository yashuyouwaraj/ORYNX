package com.orynx.memory.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Configurable OpenAI-compatible HTTP embedding provider (supports NVIDIA Build /v1/embeddings).
 * Fails closed as unavailable unless explicitly configured with provider="nvidia", apiKey, model,
 * and positive vectorDimensions. Never assumes chat-completion models serve embeddings.
 * Never logs raw input text or API keys.
 */
@Component
@Slf4j
public class NvidiaEmbeddingProvider implements EmbeddingProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SemanticMemoryProperties properties;
    private final HttpClient httpClient;

    public NvidiaEmbeddingProvider(SemanticMemoryProperties properties) {
        this.properties = properties;
        int connectTimeout = Math.max(1_000, Math.min(properties.getEmbeddingTimeoutMs(), 15_000));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeout))
                .build();
    }

    @Override
    public boolean isAvailable() {
        return properties.isEnabled()
                && "nvidia".equalsIgnoreCase(safe(properties.getEmbeddingProvider()))
                && !safe(properties.getEmbeddingApiKey()).isEmpty()
                && !safe(properties.getEmbeddingModel()).isEmpty()
                && !safe(properties.getEmbeddingBaseUrl()).isEmpty()
                && properties.getVectorDimensions() > 0;
    }

    @Override
    public String providerName() {
        return isAvailable() ? "nvidia" : "none";
    }

    @Override
    public String modelName() {
        return safe(properties.getEmbeddingModel());
    }

    @Override
    public int dimensions() {
        return properties.getVectorDimensions();
    }

    @Override
    public float[] embed(String text) {
        return embedPassage(text);
    }

    @Override
    public float[] embedPassage(String text) {
        return embedSingleWithInputType(text, "passage");
    }

    @Override
    public float[] embedQuery(String text) {
        return embedSingleWithInputType(text, "query");
    }

    private float[] embedSingleWithInputType(String text, String inputType) {
        List<float[]> batch = embedBatchWithInputType(List.of(text == null ? "" : text), inputType);
        if (batch.isEmpty()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Embedding provider returned empty result");
        }
        return batch.get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return embedBatchWithInputType(texts, "passage");
    }

    private List<float[]> embedBatchWithInputType(List<String> texts, String inputType) {
        if (!isAvailable()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Live embedding provider is not configured (semantic embedding deferred)");
        }
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        int maxChars = Math.max(64, properties.getEmbeddingMaxInputChars());
        List<String> validated = new ArrayList<>(texts.size());
        for (String t : texts) {
            String v = t == null ? "" : t.trim();
            if (v.isEmpty()) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Embedding input text must not be empty");
            }
            if (v.length() > maxChars) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INPUT_TOO_LARGE, false,
                        "Embedding input exceeds max allowed length (" + maxChars + " chars)");
            }
            validated.add(v);
        }

        String endpoint = normalizeBaseUrl(properties.getEmbeddingBaseUrl()) + "/embeddings";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getEmbeddingModel().trim());
        payload.put("input", validated.size() == 1 ? validated.get(0) : validated);
        payload.put("input_type", inputType);
        payload.put("encoding_format", "float");
        payload.put("truncate", "NONE");

        String body;
        try {
            body = MAPPER.writeValueAsString(payload);
        } catch (IOException ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Failed to serialize embedding request", ex);
        }

        int maxRetries = Math.max(0, Math.min(properties.getEmbeddingMaxRetries(), 5));
        int timeoutMs = Math.max(1_000, properties.getEmbeddingTimeoutMs());
        EmbeddingException lastErr = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + properties.getEmbeddingApiKey().trim())
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                int status = resp.statusCode();
                if (status == 429) {
                    lastErr = new EmbeddingException(EmbeddingException.ErrorCategory.RATE_LIMITED, true,
                            "Embedding provider rate limited (HTTP 429)");
                } else if (status >= 500) {
                    lastErr = new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, true,
                            "Embedding provider server error (HTTP " + status + ")");
                } else if (status < 200 || status >= 300) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                            "Embedding provider rejected request (HTTP " + status + ")");
                } else {
                    return parseEmbeddings(resp.body(), validated.size(), properties.getVectorDimensions());
                }
            } catch (HttpTimeoutException ex) {
                lastErr = new EmbeddingException(EmbeddingException.ErrorCategory.TIMEOUT, true,
                        "Embedding provider request timed out", ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                        "Embedding request interrupted", ex);
            } catch (IOException ex) {
                lastErr = new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, true,
                        "Embedding provider transport failure", ex);
            }
            if (attempt < maxRetries) {
                log.warn("Embedding provider attempt {}/{} failed: category={}",
                        attempt + 1, maxRetries + 1, lastErr.getCategory());
            }
        }
        throw lastErr != null ? lastErr
                : new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                        "Embedding provider failed after retries");
    }

    private List<float[]> parseEmbeddings(String responseBody, int expectedCount, int expectedDims) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Empty embedding response body");
        }
        try {
            JsonNode root = MAPPER.readTree(responseBody);
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != expectedCount) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Embedding response count mismatch");
            }
            List<float[]> vectors = new ArrayList<>(expectedCount);
            for (JsonNode item : data) {
                JsonNode emb = item.path("embedding");
                if (!emb.isArray() || emb.isEmpty()) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                            "Embedding item missing float array");
                }
                if (expectedDims > 0 && emb.size() != expectedDims) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.DIMENSION_MISMATCH, false,
                            "Embedding dimension mismatch: expected " + expectedDims + ", got " + emb.size());
                }
                float[] vec = new float[emb.size()];
                for (int i = 0; i < emb.size(); i++) {
                    if (!emb.get(i).isNumber()) {
                        throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                                "Embedding vector contains non-numeric entry");
                    }
                    float v = (float) emb.get(i).asDouble();
                    if (!Float.isFinite(v)) {
                        throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                                "Embedding vector contains non-finite value");
                    }
                    vec[i] = v;
                }
                vectors.add(vec);
            }
            return vectors;
        } catch (EmbeddingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Malformed embedding JSON response", ex);
        }
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String s = safe(baseUrl);
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
