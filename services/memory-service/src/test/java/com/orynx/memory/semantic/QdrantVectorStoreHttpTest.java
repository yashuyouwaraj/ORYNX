package com.orynx.memory.semantic;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QdrantVectorStoreHttpTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void missingCollectionCreatesCollectionAndSevenPayloadIndexesWithApiKey() throws Exception {
        AtomicInteger collectionPuts = new AtomicInteger();
        List<String> indexBodies = new CopyOnWriteArrayList<>();
        List<String> seenKeys = new CopyOnWriteArrayList<>();

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/collections/orynx_memories", ex -> {
            seenKeys.add(ex.getRequestHeaders().getFirst("api-key"));
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.endsWith("/index")) {
                indexBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                sendJson(ex, 200, "{\"result\":true}");
                return;
            }
            if ("GET".equalsIgnoreCase(method)) {
                sendJson(ex, 404, "{\"status\":{\"error\":\"Not found\"}}");
                return;
            }
            if ("PUT".equalsIgnoreCase(method)) {
                collectionPuts.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                sendJson(ex, 200, "{\"result\":true}");
                return;
            }
            sendJson(ex, 405, "{}");
        });
        server.start();

        QdrantVectorStore store = new QdrantVectorStore(props(port, "valid-qdrant-key", 2_000));
        store.ensureCollection(4, "Cosine");

        assertThat(collectionPuts.get()).isEqualTo(1);
        assertThat(indexBodies).hasSize(7);
        assertThat(seenKeys).isNotEmpty().allMatch("valid-qdrant-key"::equals);
    }

    @Test
    void existingValidCollectionIsIdempotentAndRecoversPayloadIndexesWithoutRecreate() throws Exception {
        AtomicInteger collectionPuts = new AtomicInteger();
        AtomicInteger indexPuts = new AtomicInteger();

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/collections/orynx_memories", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/index")) {
                indexPuts.incrementAndGet();
                ex.getRequestBody().readAllBytes();
                sendJson(ex, 200, "{\"result\":true}");
                return;
            }
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                collectionPuts.incrementAndGet();
                sendJson(ex, 200, "{\"result\":true}");
                return;
            }
            sendJson(ex, 200, "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4,\"distance\":\"Cosine\"}}}}}");
        });
        server.start();

        QdrantVectorStore store = new QdrantVectorStore(props(port, "valid-qdrant-key", 2_000));
        store.ensureCollection(4, "Cosine");
        store.ensureCollection(4, "Cosine");

        assertThat(collectionPuts.get()).isZero();
        assertThat(indexPuts.get()).isEqualTo(14); // 7 per idempotent call, recovers partial init safely
    }

    @Test
    void wrongDimensionsOrDistanceFailClosedWithoutRecreatingCollection() throws Exception {
        AtomicInteger collectionPuts = new AtomicInteger();
        String[] body = new String[]{
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":8,\"distance\":\"Cosine\"}}}}}"
        };

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/collections/orynx_memories", ex -> {
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                collectionPuts.incrementAndGet();
            }
            sendJson(ex, 200, body[0]);
        });
        server.start();

        QdrantVectorStore store = new QdrantVectorStore(props(port, "valid-qdrant-key", 2_000));
        assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("dimension mismatch");

        body[0] = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4,\"distance\":\"Dot\"}}}}}";
        assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("distance mismatch");

        assertThat(collectionPuts.get()).isZero();
    }

    @Test
    void http401And403And500FailFastWithoutDestructivePut() throws Exception {
        for (int status : new int[]{401, 403, 500}) {
            AtomicInteger putCalls = new AtomicInteger();
            HttpServer s = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            int port = s.getAddress().getPort();
            s.createContext("/collections/orynx_memories", ex -> {
                if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                    putCalls.incrementAndGet();
                }
                sendJson(ex, status, "{\"status\":{\"error\":\"err\"}}");
            });
            s.start();
            try {
                QdrantVectorStore store = new QdrantVectorStore(props(port, "bad-key", 2_000));
                assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("HTTP " + status);
                assertThat(putCalls.get()).isZero();
            } finally {
                s.stop(0);
            }
        }
    }

    @Test
    void timeoutAndUnavailableQdrantFailClosed() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/readyz", ex -> {
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendJson(ex, 200, "ok");
        });
        server.createContext("/collections/orynx_memories", ex -> {
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sendJson(ex, 200, "{}");
        });
        server.start();

        QdrantVectorStore slowStore = new QdrantVectorStore(props(port, "k", 1_000));
        assertThat(slowStore.healthCheck()).isFalse();
        assertThatThrownBy(() -> slowStore.ensureCollection(4, "Cosine"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Qdrant transport failure");

        // Unavailable port
        int closedPort = port;
        server.stop(0);
        server = null;
        QdrantVectorStore offlineStore = new QdrantVectorStore(props(closedPort, "k", 1_000));
        assertThat(offlineStore.healthCheck()).isFalse();
        assertThatThrownBy(() -> offlineStore.ensureCollection(4, "Cosine"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void nvidiaEmbeddingProviderSendsPassageAndQueryInputTypeWithTruncateNone() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/v1/embeddings", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"data\":[{\"embedding\":[0.25,0.5,0.75,1.0]}]}");
        });
        server.start();

        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setEmbeddingProvider("nvidia");
        p.setEmbeddingBaseUrl("http://127.0.0.1:" + port + "/v1");
        p.setEmbeddingApiKey("test-nv-key");
        p.setEmbeddingModel("test-model-id");
        p.setVectorDimensions(4);
        NvidiaEmbeddingProvider provider = new NvidiaEmbeddingProvider(p);

        assertThat(provider.embedPassage("indexed document")).hasSize(4);
        assertThat(provider.embedQuery("search query")).hasSize(4);
        assertThat(bodies).hasSize(2);
        assertThat(bodies.get(0)).contains("\"input_type\":\"passage\"").contains("\"truncate\":\"NONE\"");
        assertThat(bodies.get(1)).contains("\"input_type\":\"query\"").contains("\"truncate\":\"NONE\"");
    }

    @Test
    void composeQdrantHealthcheckUsesAuthenticatedReadyzWithoutHardcodedKey() throws Exception {
        java.nio.file.Path composePath = java.nio.file.Path.of("..", "..", "docker-compose.yml");
        String yaml = java.nio.file.Files.readString(composePath, StandardCharsets.UTF_8);
        int start = yaml.indexOf("\n  qdrant:");
        int end = yaml.indexOf("\n  memory-service:", start);
        assertThat(start).isGreaterThan(0);
        assertThat(end).isGreaterThan(start);
        String block = yaml.substring(start, end);

        assertThat(block).contains("image: qdrant/qdrant:v1.13.6");
        assertThat(block).contains("profiles: [\"semantic-memory\"]");
        assertThat(block).contains("QDRANT__SERVICE__API_KEY: ${QDRANT_API_KEY:-}");
        assertThat(block).contains("GET /readyz HTTP/1.1");
        assertThat(block).contains("api-key: %s");
        assertThat(block).contains("[ -n \"$$QDRANT__SERVICE__API_KEY\" ]");
        assertThat(block).contains("HTTP/1.[01]\\ 200*");
        assertThat(block).doesNotContain("wget");
        assertThat(block).doesNotContain("curl");
        assertThat(block).doesNotContain("ports:");
        assertThat(block).contains("expose:");
        assertThat(block).contains("orynx_qdrant_data:/qdrant/storage");
        assertThat(block).contains("orynx-backend");
        assertThat(block).contains("interval: 15s");
        assertThat(block).contains("timeout: 5s");
        assertThat(block).contains("retries: 5");
        assertThat(block).contains("start_period: 15s");
    }

    private static SemanticMemoryProperties props(int port, String apiKey, int timeoutMs) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantUrl("http://127.0.0.1:" + port);
        p.setQdrantApiKey(apiKey);
        p.setCollectionName("orynx_memories");
        p.setQdrantTimeoutMs(timeoutMs);
        return p;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
