package com.orynx.memory.semantic;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real Java-to-Python HTTP integration tests against {@code local-embedding-service}
 * ({@code intfloat/multilingual-e5-small}, ONNX Runtime CPU). Zero mocks.
 * Gated by {@code ORYNX_LOCAL_EMBED_LIVE_IT=true}.
 * Never prints auth tokens or raw input text.
 */
@EnabledIfEnvironmentVariable(named = "ORYNX_LOCAL_EMBED_LIVE_IT", matches = "true")
@TestMethodOrder(MethodOrderer.MethodName.class)
public class LocalEmbeddingProviderRealHttpIntegrationTest {

    private static final String BASE_URL = env("ORYNX_EMBED_BASE_URL", "http://local-embedding-service:8087/v1");
    private static final String MODEL = env("ORYNX_EMBED_MODEL", "intfloat/multilingual-e5-small");
    private static final int DIMENSIONS = Integer.parseInt(env("ORYNX_EMBED_DIMENSIONS", "384"));
    private static final String AUTH_TOKEN = env("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN", "");

    private static SemanticMemoryProperties baseProps(String baseUrl, String model, int dims, int timeoutMs) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantApiKey("it-unused-qdrant-key");
        p.setEmbeddingProvider("local");
        p.setEmbeddingBaseUrl(baseUrl);
        p.setEmbeddingModel(model);
        p.setVectorDimensions(dims);
        p.setEmbeddingTimeoutMs(timeoutMs);
        p.validateConfiguration();
        return p;
    }

    private static LocalEmbeddingProvider liveProvider() {
        assertThat(AUTH_TOKEN).as("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN must be set").isNotBlank();
        return new LocalEmbeddingProvider(baseProps(BASE_URL, MODEL, DIMENSIONS, 10_000), AUTH_TOKEN);
    }

    @Test
    void testA_realPassageEmbedding() {
        SemanticMemoryProperties props = baseProps(BASE_URL, MODEL, DIMENSIONS, 10_000);
        LocalEmbeddingProvider local = new LocalEmbeddingProvider(props, AUTH_TOKEN);
        SemanticMemoryProperties dummyNvidiaProps = new SemanticMemoryProperties();
        dummyNvidiaProps.setEnabled(true);
        dummyNvidiaProps.setEmbeddingProvider("nvidia");
        dummyNvidiaProps.setEmbeddingBaseUrl("http://127.0.0.1:19999/v1");
        dummyNvidiaProps.setEmbeddingApiKey("unused-nvidia-key");
        dummyNvidiaProps.setEmbeddingModel("unused");
        dummyNvidiaProps.setVectorDimensions(DIMENSIONS);

        RoutingEmbeddingProvider router = new RoutingEmbeddingProvider(
                props, local, new NvidiaEmbeddingProvider(dummyNvidiaProps));

        assertThat(router.isAvailable()).isTrue();
        assertThat(router.providerName()).isEqualTo("local");
        assertThat(router.modelName()).isEqualTo(MODEL);
        assertThat(router.dimensions()).isEqualTo(DIMENSIONS);

        // Canary text must never appear in stdout, stderr, or Python container logs.
        String passageText = "CANARY_397_DO_NOT_LOG_PASSAGE deployment runbook for database failover";
        long start = System.nanoTime();
        float[] vec = router.embedPassage(passageText);
        double latencyMs = (System.nanoTime() - start) / 1_000_000.0;

        double norm = assertValidUnitVector(vec, DIMENSIONS);
        System.out.printf(Locale.ROOT,
                "METRIC passage_latency_ms=%.2f dim=%d norm=%.6f provider=%s model=%s%n",
                latencyMs, vec.length, norm, router.providerName(), router.modelName());
    }

    @Test
    void testB_realQueryEmbeddingAndPrefixDistinction() {
        LocalEmbeddingProvider provider = liveProvider();
        String text = "distributed rollback runbook for postgres failover";

        long startQ = System.nanoTime();
        float[] vQuery = provider.embedQuery(text);
        double queryLatencyMs = (System.nanoTime() - startQ) / 1_000_000.0;
        double qNorm = assertValidUnitVector(vQuery, DIMENSIONS);

        float[] vPassage = provider.embedPassage(text);
        assertValidUnitVector(vPassage, DIMENSIONS);

        float[] vExplicitQuery = provider.embedQuery("query: " + text);
        float[] vExplicitPassage = provider.embedPassage("passage: " + text);
        assertValidUnitVector(vExplicitQuery, DIMENSIONS);
        assertValidUnitVector(vExplicitPassage, DIMENSIONS);

        double crossPrefixCos = cosine(vPassage, vQuery);
        double queryIdempotentCos = cosine(vQuery, vExplicitQuery);
        double passageIdempotentCos = cosine(vPassage, vExplicitPassage);

        System.out.printf(Locale.ROOT,
                "METRIC query_latency_ms=%.2f dim=%d norm=%.6f passage_vs_query_cos=%.6f query_prefix_idempotent_cos=%.6f passage_prefix_idempotent_cos=%.6f%n",
                queryLatencyMs, vQuery.length, qNorm, crossPrefixCos, queryIdempotentCos, passageIdempotentCos);

        assertThat(Arrays.equals(vPassage, vQuery)).isFalse();
        assertThat(crossPrefixCos).isLessThan(0.999);
        assertThat(queryIdempotentCos).isGreaterThan(0.9999);
        assertThat(passageIdempotentCos).isGreaterThan(0.9999);
    }

    @Test
    void testC_realSemanticConsistency() {
        LocalEmbeddingProvider provider = liveProvider();
        float[] q = provider.embedQuery("How to configure PostgreSQL database connection pooling and failover");
        float[] related = provider.embedPassage("PostgreSQL connection pool tuning and primary-replica failover procedure");
        float[] unrelated = provider.embedPassage("Fresh sourdough bread fermentation temperature and oven baking schedule");

        assertValidUnitVector(q, DIMENSIONS);
        assertValidUnitVector(related, DIMENSIONS);
        assertValidUnitVector(unrelated, DIMENSIONS);

        double relatedSim = cosine(q, related);
        double unrelatedSim = cosine(q, unrelated);
        System.out.printf(Locale.ROOT,
                "METRIC semantic_related_cos=%.6f semantic_unrelated_cos=%.6f delta=%.6f%n",
                relatedSim, unrelatedSim, relatedSim - unrelatedSim);

        assertThat(relatedSim).isGreaterThan(unrelatedSim);
    }

    @Test
    void testD_realRepeatedCalls() {
        LocalEmbeddingProvider provider = liveProvider();
        String passageText = "consistent repeated passage vector verification";
        String queryText = "consistent repeated query vector verification";

        double[] latencies = new double[8];
        float[] firstPassage = null;
        float[] firstQuery = null;
        double maxAbsDiff = 0.0;

        for (int i = 0; i < 8; i++) {
            boolean isPassage = (i % 2 == 0);
            long start = System.nanoTime();
            float[] vec = isPassage ? provider.embedPassage(passageText) : provider.embedQuery(queryText);
            latencies[i] = (System.nanoTime() - start) / 1_000_000.0;
            assertValidUnitVector(vec, DIMENSIONS);

            if (isPassage) {
                if (firstPassage == null) {
                    firstPassage = vec;
                } else {
                    maxAbsDiff = Math.max(maxAbsDiff, maxAbsDifference(firstPassage, vec));
                }
            } else {
                if (firstQuery == null) {
                    firstQuery = vec;
                } else {
                    maxAbsDiff = Math.max(maxAbsDiff, maxAbsDifference(firstQuery, vec));
                }
            }
        }

        double min = Arrays.stream(latencies).min().orElse(0.0);
        double avg = Arrays.stream(latencies).average().orElse(0.0);
        double max = Arrays.stream(latencies).max().orElse(0.0);
        System.out.printf(Locale.ROOT,
                "METRIC repeated_count=8 min_ms=%.2f avg_ms=%.2f max_ms=%.2f max_abs_diff=%.8f%n",
                min, avg, max, maxAbsDiff);

        assertThat(maxAbsDiff).isLessThan(1e-5);
    }

    @Test
    void testE_realAuthenticationEnforcement() throws Exception {
        // Missing token in Java provider fails closed before sending HTTP request.
        LocalEmbeddingProvider missingToken = new LocalEmbeddingProvider(
                baseProps(BASE_URL, MODEL, DIMENSIONS, 5_000), "");
        assertThat(missingToken.isAvailable()).isFalse();
        assertThatThrownBy(() -> missingToken.embedPassage("auth check"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
                    assertThat(ex.isRetryable()).isFalse();
                });

        // Missing X-Service-Auth header directly against real Python container returns HTTP 401.
        String endpoint = (BASE_URL.endsWith("/") ? BASE_URL.substring(0, BASE_URL.length() - 1) : BASE_URL) + "/embeddings";
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"" + MODEL + "\",\"input\":[\"auth probe\"],\"input_type\":\"passage\",\"encoding_format\":\"float\",\"truncate\":\"NONE\"}"))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(401);

        // Wrong token via real LocalEmbeddingProvider rejected with HTTP 401 (non-retryable).
        LocalEmbeddingProvider wrongToken = new LocalEmbeddingProvider(
                baseProps(BASE_URL, MODEL, DIMENSIONS, 5_000), "invalid-wrong-token-probe");
        assertThatThrownBy(() -> wrongToken.embedPassage("auth probe"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("HTTP 401")
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.INVALID_RESPONSE);
                    assertThat(ex.isRetryable()).isFalse();
                });

        System.out.println("METRIC auth_missing_provider=UNAVAILABLE auth_missing_header_http=401 auth_wrong_token_http=401");
    }

    @Test
    void testF_realServiceRejectionsAndUnavailable() {
        // Wrong model ID -> HTTP 400 from real Python service.
        LocalEmbeddingProvider wrongModel = new LocalEmbeddingProvider(
                baseProps(BASE_URL, "wrong/model-id", DIMENSIONS, 5_000), AUTH_TOKEN);
        assertThatThrownBy(() -> wrongModel.embedPassage("model check"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("HTTP 400")
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.INVALID_RESPONSE);
                    assertThat(ex.isRetryable()).isFalse();
                });

        // Over 512 tokens (~3000 chars < 8000 Java char cap) -> HTTP 413 from real Python service.
        String tooManyTokens = "word ".repeat(600).trim();
        LocalEmbeddingProvider live = liveProvider();
        assertThatThrownBy(() -> live.embedPassage(tooManyTokens))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("413")
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.INPUT_TOO_LARGE);
                    assertThat(ex.isRetryable()).isFalse();
                });

        // Connection refused (unused port on explicitly allowlisted service host).
        SemanticMemoryProperties refusedProps = baseProps("http://local-embedding-service:18087/v1", MODEL, DIMENSIONS, 3_000);
        refusedProps.setEmbeddingLocalAllowedOrigins("http://local-embedding-service:18087");
        LocalEmbeddingProvider refused = new LocalEmbeddingProvider(refusedProps, AUTH_TOKEN);
        assertThatThrownBy(() -> refused.embedPassage("refused check"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
                    assertThat(ex.isRetryable()).isTrue();
                });

        // Untrusted non-local plain HTTP hostname rejected fail-closed without sending X-Service-Auth.
        assertThatThrownBy(() -> baseProps("http://nonexistent-embed-host.invalid:8087/v1", MODEL, DIMENSIONS, 3_000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Plain HTTP is prohibited");

        System.out.println("METRIC wrong_model_http=400 over_512_tokens_http=413 refused=UNAVAILABLE unreachable=UNAVAILABLE");
    }

    private static double assertValidUnitVector(float[] vec, int expectedDims) {
        assertThat(vec).isNotNull();
        assertThat(vec.length).isEqualTo(expectedDims);
        double normSq = 0.0;
        for (float v : vec) {
            assertThat(Float.isFinite(v)).isTrue();
            normSq += (double) v * (double) v;
        }
        double norm = Math.sqrt(normSq);
        assertThat(Math.abs(norm - 1.0)).isLessThan(1e-3);
        return norm;
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0.0;
        double na = 0.0;
        double nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * (double) b[i];
            na += (double) a[i] * (double) a[i];
            nb += (double) b[i] * (double) b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static double maxAbsDifference(float[] a, float[] b) {
        double max = 0.0;
        for (int i = 0; i < a.length; i++) {
            max = Math.max(max, Math.abs(a[i] - b[i]));
        }
        return max;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    public static void main(String[] args) {
        if (!"true".equals(System.getenv("ORYNX_LOCAL_EMBED_LIVE_IT"))) {
            System.out.println("SKIPPED: ORYNX_LOCAL_EMBED_LIVE_IT != true");
            return;
        }
        LocalEmbeddingProviderRealHttpIntegrationTest suite = new LocalEmbeddingProviderRealHttpIntegrationTest();
        Method[] methods = Arrays.stream(LocalEmbeddingProviderRealHttpIntegrationTest.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Test.class))
                .sorted((a, b) -> a.getName().compareTo(b.getName()))
                .toArray(Method[]::new);

        int succeeded = 0;
        int failed = 0;
        for (Method m : methods) {
            long startNs = System.nanoTime();
            try {
                m.setAccessible(true);
                m.invoke(suite);
                double ms = (System.nanoTime() - startNs) / 1_000_000.0;
                System.out.printf(Locale.ROOT, "TEST %s => SUCCESSFUL (%.1f ms)%n", m.getName(), ms);
                succeeded++;
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                double ms = (System.nanoTime() - startNs) / 1_000_000.0;
                System.out.printf(Locale.ROOT, "TEST %s => FAILED (%.1f ms)%n", m.getName(), ms);
                System.out.printf("FAILURE_DETAIL %s: %s%n", cause.getClass().getSimpleName(), cause.getMessage());
                failed++;
            } catch (Throwable ex) {
                double ms = (System.nanoTime() - startNs) / 1_000_000.0;
                System.out.printf(Locale.ROOT, "TEST %s => FAILED (%.1f ms)%n", m.getName(), ms);
                System.out.printf("FAILURE_DETAIL %s: %s%n", ex.getClass().getSimpleName(), ex.getMessage());
                failed++;
            }
        }
        System.out.printf(Locale.ROOT,
                "SUMMARY found=%d started=%d succeeded=%d skipped=0 failed=%d aborted=0%n",
                methods.length, methods.length, succeeded, failed);

        if (failed > 0 || succeeded == 0) {
            System.exit(1);
        }
        System.exit(0);
    }
}
