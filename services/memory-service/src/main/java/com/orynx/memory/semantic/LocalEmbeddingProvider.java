package com.orynx.memory.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.Set;

/**
 * Zero-cost local embedding provider calling the internal {@code local-embedding-service}
 * ({@code intfloat/multilingual-e5-small}, ONNX Runtime CPU) with {@code X-Service-Auth}.
 * Enforces strict endpoint origin allowlisting before attaching credentials, disables redirects,
 * never fabricates fallback vectors, never switches silently to another provider,
 * and never logs raw input text or service-auth tokens.
 */
@Component
@Slf4j
public class LocalEmbeddingProvider implements EmbeddingProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String SERVICE_AUTH_HEADER = "X-Service-Auth";
    private static final Set<String> APPROVED_PLAIN_HTTP_HOSTS = Set.of(
            "local-embedding-service", "127.0.0.1", "localhost", "::1"
    );

    private final SemanticMemoryProperties properties;
    private final String internalServiceAuthToken;
    private final HttpClient httpClient;

    public LocalEmbeddingProvider(SemanticMemoryProperties properties) {
        this(properties, "");
    }

    @Autowired
    public LocalEmbeddingProvider(
            SemanticMemoryProperties properties,
            @Value("${orynx.internal.service-auth-token:}") String internalServiceAuthToken
    ) {
        this.properties = properties;
        this.internalServiceAuthToken = safe(internalServiceAuthToken);
        int connectTimeout = Math.max(1_000, Math.min(properties.getEmbeddingTimeoutMs(), 15_000));
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeout))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public boolean isAvailable() {
        return properties.isEnabled()
                && "local".equalsIgnoreCase(safe(properties.getEmbeddingProvider()))
                && isTrustedEndpoint(properties.getEmbeddingBaseUrl(), properties.getEmbeddingLocalAllowedOrigins())
                && !safe(properties.getEmbeddingModel()).isEmpty()
                && properties.getVectorDimensions() > 0
                && !internalServiceAuthToken.isEmpty();
    }

    public static boolean isTrustedEndpoint(String rawBaseUrl, String allowedOriginsCsv) {
        try {
            validateTrustedEndpoint(rawBaseUrl, allowedOriginsCsv);
            return true;
        } catch (EmbeddingException ex) {
            return false;
        }
    }

    /**
     * Validates that the configured local embedding base URL is safe to receive {@code X-Service-Auth}.
     * Rejects malformed URLs, user-info, queries, fragments, non-http/https schemes, unexpected ports,
     * plain HTTP to non-local hosts, and any origin not explicitly present in {@code allowedOriginsCsv}.
     */
    public static URI validateTrustedEndpoint(String rawBaseUrl, String allowedOriginsCsv) {
        String base = normalizeBaseUrl(rawBaseUrl);
        if (base.isEmpty()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(base);
        } catch (IllegalArgumentException ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Malformed local embedding base URL", ex);
        }
        if (uri.getRawUserInfo() != null) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL must not contain user-info");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL must not contain query or fragment components");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL must use http or https");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.isBlank()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL must specify a valid host");
        }
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        if (port < 1 || port > 65535) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding base URL port is invalid");
        }
        if ("http".equals(scheme) && !APPROVED_PLAIN_HTTP_HOSTS.contains(host)) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Plain HTTP is prohibited for non-local embedding host: " + host);
        }
        String canonicalOrigin = formatCanonicalOrigin(scheme, host, port);
        Set<String> allowlist = parseAllowedOrigins(allowedOriginsCsv);
        if (!allowlist.contains(canonicalOrigin)) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Local embedding origin is not in explicit allowlist: " + canonicalOrigin);
        }
        return URI.create(base + "/embeddings");
    }

    private static Set<String> parseAllowedOrigins(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        java.util.HashSet<String> origins = new java.util.HashSet<>();
        for (String token : csv.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                URI u = URI.create(trimmed);
                if (u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) {
                    continue;
                }
                String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                if (!"http".equals(s) && !"https".equals(s)) {
                    continue;
                }
                String h = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
                if (h.startsWith("[") && h.endsWith("]")) {
                    h = h.substring(1, h.length() - 1);
                }
                if (h.isBlank()) {
                    continue;
                }
                int p = u.getPort() == -1 ? ("https".equals(s) ? 443 : 80) : u.getPort();
                if (p < 1 || p > 65535) {
                    continue;
                }
                if ("http".equals(s) && !APPROVED_PLAIN_HTTP_HOSTS.contains(h)) {
                    continue;
                }
                origins.add(formatCanonicalOrigin(s, h, p));
            } catch (IllegalArgumentException ignored) {
                // Ignore malformed allowlist entry (fail closed).
            }
        }
        return origins;
    }

    private static String formatCanonicalOrigin(String scheme, String host, int port) {
        String formattedHost = host.contains(":") ? "[" + host + "]" : host;
        return scheme + "://" + formattedHost + ":" + port;
    }

    @Override
    public String providerName() {
        return isAvailable() ? "local" : "none";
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
        return embedSingle(text, "passage");
    }

    @Override
    public float[] embedQuery(String text) {
        return embedSingle(text, "query");
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return embedBatchWithInputType(texts, "passage");
    }

    private float[] embedSingle(String text, String inputType) {
        List<float[]> batch = embedBatchWithInputType(List.of(text == null ? "" : text), inputType);
        if (batch.isEmpty()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Local embedding service returned empty result");
        }
        return batch.get(0);
    }

    private List<float[]> embedBatchWithInputType(List<String> texts, String inputType) {
        if (!isAvailable()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Local embedding provider is not configured");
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

        // Strictly validate endpoint origin BEFORE building request or attaching X-Service-Auth.
        URI endpointUri = validateTrustedEndpoint(
                properties.getEmbeddingBaseUrl(), properties.getEmbeddingLocalAllowedOrigins());
        String expectedModel = safe(properties.getEmbeddingModel());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", expectedModel);
        payload.put("input", validated);
        payload.put("input_type", inputType);
        payload.put("encoding_format", "float");
        payload.put("truncate", "NONE");

        String body;
        try {
            body = MAPPER.writeValueAsString(payload);
        } catch (IOException ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.CONFIGURATION, false,
                    "Failed to serialize local embedding request", ex);
        }

        int timeoutMs = Math.max(1_000, properties.getEmbeddingTimeoutMs());
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(endpointUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .header(SERVICE_AUTH_HEADER, internalServiceAuthToken)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Local embedding authentication rejected (HTTP " + status + ")");
            }
            if (status == 413) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INPUT_TOO_LARGE, false,
                        "Local embedding input exceeds token limit (HTTP 413)");
            }
            if (status == 429) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.RATE_LIMITED, true,
                        "Local embedding capacity exceeded (HTTP 429)");
            }
            if (status >= 500) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, true,
                        "Local embedding service unavailable (HTTP " + status + ")");
            }
            if (status < 200 || status >= 300) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Local embedding request rejected (HTTP " + status + ")");
            }
            return parseResponse(resp.body(), validated.size(), expectedModel, properties.getVectorDimensions());
        } catch (EmbeddingException ex) {
            throw ex;
        } catch (HttpTimeoutException ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.TIMEOUT, true,
                    "Local embedding request timed out", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Local embedding request interrupted", ex);
        } catch (IOException ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, true,
                    "Local embedding transport failure", ex);
        }
    }

    private List<float[]> parseResponse(String responseBody, int expectedCount, String expectedModel, int expectedDims) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Empty local embedding response body");
        }
        try {
            JsonNode root = MAPPER.readTree(responseBody);
            String returnedModel = root.path("model").asText("");
            if (!returnedModel.isEmpty() && !expectedModel.equals(returnedModel)) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Local embedding model mismatch: expected " + expectedModel + ", got " + returnedModel);
            }
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != expectedCount) {
                throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                        "Local embedding response count mismatch");
            }
            List<float[]> vectors = new ArrayList<>(expectedCount);
            for (JsonNode item : data) {
                JsonNode emb = item.path("embedding");
                if (!emb.isArray() || emb.isEmpty()) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                            "Local embedding item missing float array");
                }
                if (expectedDims > 0 && emb.size() != expectedDims) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.DIMENSION_MISMATCH, false,
                            "Local embedding dimension mismatch: expected " + expectedDims + ", got " + emb.size());
                }
                float[] vec = new float[emb.size()];
                double normSq = 0.0;
                for (int i = 0; i < emb.size(); i++) {
                    if (!emb.get(i).isNumber()) {
                        throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                                "Local embedding vector contains non-numeric entry");
                    }
                    float v = (float) emb.get(i).asDouble();
                    if (!Float.isFinite(v)) {
                        throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                                "Local embedding vector contains non-finite value");
                    }
                    vec[i] = v;
                    normSq += (double) v * (double) v;
                }
                if (normSq <= 1e-12 || !Double.isFinite(normSq)) {
                    throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                            "Local embedding vector has zero or non-finite norm");
                }
                vectors.add(vec);
            }
            return vectors;
        } catch (EmbeddingException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.INVALID_RESPONSE, false,
                    "Malformed local embedding JSON response", ex);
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
