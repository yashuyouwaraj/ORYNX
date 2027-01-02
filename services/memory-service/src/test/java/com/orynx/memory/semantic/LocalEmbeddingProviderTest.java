package com.orynx.memory.semantic;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalEmbeddingProviderTest {

    private static final String TOKEN = "unit-local-service-auth-token";
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void sendsPassageAndQueryRequestsWithServiceAuthAndParsesVectors() throws Exception {
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> authHeaders = new CopyOnWriteArrayList<>();
        int port = startServer(ex -> {
            authHeaders.add(ex.getRequestHeaders().getFirst("X-Service-Auth"));
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sendJson(ex, 200, "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[0.6,0.8,0.0,0.0]}]}");
        });

        LocalEmbeddingProvider provider = new LocalEmbeddingProvider(localProps(port), TOKEN);
        assertThat(provider.isAvailable()).isTrue();
        assertThat(provider.embedPassage("stored doc")).hasSize(4);
        assertThat(provider.embedQuery("search q")).hasSize(4);

        assertThat(authHeaders).containsExactly(TOKEN, TOKEN);
        assertThat(bodies.get(0)).contains("\"input\":[\"stored doc\"]").contains("\"input_type\":\"passage\"").contains("\"truncate\":\"NONE\"");
        assertThat(bodies.get(1)).contains("\"input\":[\"search q\"]").contains("\"input_type\":\"query\"");
    }

    @Test
    void rejectsModelMismatchDimMismatchZeroNormAndInvalidVectors() throws Exception {
        String[] response = new String[1];
        int port = startServer(ex -> sendJson(ex, 200, response[0]));
        LocalEmbeddingProvider provider = new LocalEmbeddingProvider(localProps(port), TOKEN);

        response[0] = "{\"model\":\"wrong-model\",\"data\":[{\"embedding\":[1,0,0,0]}]}";
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("model mismatch");

        response[0] = "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[1,0]}]}";
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("dimension mismatch");

        response[0] = "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[0,0,0,0]}]}";
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("zero");
    }

    @Test
    void mapsHttp401_403_413_429_503AndTimeoutAndRoutingCorrectly() throws Exception {
        int[] code = new int[1];
        long[] delayMs = new long[]{0L};
        int port = startServer(ex -> {
            if (delayMs[0] > 0) {
                try { Thread.sleep(delayMs[0]); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            sendJson(ex, code[0], "{\"detail\":\"err\"}");
        });
        SemanticMemoryProperties props = localProps(port);
        props.setEmbeddingTimeoutMs(1_000);
        LocalEmbeddingProvider provider = new LocalEmbeddingProvider(props, TOKEN);

        for (int s : new int[]{401, 403}) {
            code[0] = s;
            assertThatThrownBy(() -> provider.embedPassage("x"))
                    .isInstanceOf(EmbeddingException.class)
                    .satisfies(e -> assertThat(((EmbeddingException) e).isRetryable()).isFalse());
        }
        code[0] = 413;
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> assertThat(((EmbeddingException) e).getCategory()).isEqualTo(EmbeddingException.ErrorCategory.INPUT_TOO_LARGE));
        code[0] = 429;
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> assertThat(((EmbeddingException) e).isRetryable()).isTrue());
        code[0] = 503;
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> assertThat(((EmbeddingException) e).isRetryable()).isTrue());

        code[0] = 200;
        delayMs[0] = 2_000L;
        assertThatThrownBy(() -> provider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> assertThat(((EmbeddingException) e).getCategory()).isEqualTo(EmbeddingException.ErrorCategory.TIMEOUT));

        // Routing preserves explicit provider selection (never falls back to nvidia)
        SemanticMemoryProperties noneProps = new SemanticMemoryProperties();
        RoutingEmbeddingProvider router = new RoutingEmbeddingProvider(noneProps, provider, new NvidiaEmbeddingProvider(noneProps));
        assertThat(router.isAvailable()).isFalse();
        assertThat(router.providerName()).isEqualTo("none");

        RoutingEmbeddingProvider localRouter = new RoutingEmbeddingProvider(props, provider, new NvidiaEmbeddingProvider(props));
        assertThat(localRouter.providerName()).isEqualTo("local");
    }

    @Test
    void localPropertiesValidateWithoutNvidiaApiKey() {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantApiKey("qdrant-test-key");
        p.setEmbeddingProvider("local");
        p.setEmbeddingBaseUrl("http://local-embedding-service:8087/v1");
        p.setEmbeddingModel("intfloat/multilingual-e5-small");
        p.setVectorDimensions(384);
        p.validateConfiguration();
    }

    private SemanticMemoryProperties localProps(int port) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantApiKey("qdrant-key");
        p.setEmbeddingProvider("local");
        p.setEmbeddingBaseUrl("http://127.0.0.1:" + port + "/v1");
        p.setEmbeddingModel("intfloat/multilingual-e5-small");
        p.setVectorDimensions(4);
        return p;
    }

    private int startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/embeddings", handler);
        server.start();
        return server.getAddress().getPort();
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
