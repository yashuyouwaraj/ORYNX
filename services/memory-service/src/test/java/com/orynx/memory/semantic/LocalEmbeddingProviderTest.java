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

    // Controlled-stub tests for invalid payloads that cannot safely be induced from the real Python service.
    @Test
    void rejectsMalformedJsonMissingEmbeddingEmptyVectorAndNonFiniteValues() throws Exception {
        String[] response = new String[1];
        int port = startServer(ex -> sendJson(ex, 200, response[0]));
        LocalEmbeddingProvider provider = new LocalEmbeddingProvider(localProps(port), TOKEN);

        String[] invalidPayloads = new String[]{
                "{not-json",
                "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{}]}",
                "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[]}]}",
                "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[NaN,0,0,0]}]}",
                "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[\"Infinity\",0,0,0]}]}",
                "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[1e308,0,0,0]}]}"
        };

        for (String payload : invalidPayloads) {
            response[0] = payload;
            assertThatThrownBy(() -> provider.embedPassage("x"))
                    .isInstanceOf(EmbeddingException.class)
                    .satisfies(e -> {
                        EmbeddingException ex = (EmbeddingException) e;
                        assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.INVALID_RESPONSE);
                        assertThat(ex.isRetryable()).isFalse();
                    });
        }
    }

    // Controlled-stub tests for missing auth, 500/502, connection refused, and zero NVIDIA fallback.
    @Test
    void handlesConnectionRefusedHttp500And502MissingAuthAndNeverFallsBackToNvidia() throws Exception {
        LocalEmbeddingProvider unconfigured = new LocalEmbeddingProvider(localProps(18087), "   ");
        assertThat(unconfigured.isAvailable()).isFalse();
        assertThatThrownBy(() -> unconfigured.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
                    assertThat(ex.isRetryable()).isFalse();
                });

        int[] code = new int[1];
        int localPort = startServer(ex -> sendJson(ex, code[0], "{\"detail\":\"err\"}"));
        SemanticMemoryProperties props = localProps(localPort);
        props.setEmbeddingTimeoutMs(1_500);
        LocalEmbeddingProvider localProvider = new LocalEmbeddingProvider(props, TOKEN);

        for (int status : new int[]{500, 502}) {
            code[0] = status;
            assertThatThrownBy(() -> localProvider.embedPassage("x"))
                    .isInstanceOf(EmbeddingException.class)
                    .satisfies(e -> {
                        EmbeddingException ex = (EmbeddingException) e;
                        assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
                        assertThat(ex.isRetryable()).isTrue();
                    });
        }

        // Spy NVIDIA server must receive 0 requests when local provider fails.
        java.util.concurrent.atomic.AtomicInteger nvidiaCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer nvidiaSpy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        nvidiaSpy.createContext("/v1/embeddings", ex -> {
            nvidiaCalls.incrementAndGet();
            sendJson(ex, 200, "{\"data\":[{\"embedding\":[1,0,0,0]}]}");
        });
        nvidiaSpy.start();
        try {
            SemanticMemoryProperties routerProps = localProps(localPort);
            routerProps.setEmbeddingApiKey("spy-nv-key");
            SemanticMemoryProperties nvidiaProps = new SemanticMemoryProperties();
            nvidiaProps.setEnabled(true);
            nvidiaProps.setEmbeddingProvider("nvidia");
            nvidiaProps.setEmbeddingBaseUrl("http://127.0.0.1:" + nvidiaSpy.getAddress().getPort() + "/v1");
            nvidiaProps.setEmbeddingApiKey("spy-nv-key");
            nvidiaProps.setEmbeddingModel("nv-spy-model");
            nvidiaProps.setVectorDimensions(4);

            RoutingEmbeddingProvider router = new RoutingEmbeddingProvider(
                    routerProps,
                    localProvider,
                    new NvidiaEmbeddingProvider(nvidiaProps)
            );

            for (int status : new int[]{503, 401}) {
                code[0] = status;
                assertThatThrownBy(() -> router.embedPassage("x"))
                        .isInstanceOf(EmbeddingException.class);
            }
            assertThat(nvidiaCalls.get()).isZero();
        } finally {
            nvidiaSpy.stop(0);
        }

        // Connection refused on stopped loopback port.
        server.stop(0);
        server = null;
        LocalEmbeddingProvider offlineProvider = new LocalEmbeddingProvider(localProps(localPort), TOKEN);
        assertThatThrownBy(() -> offlineProvider.embedPassage("x"))
                .isInstanceOf(EmbeddingException.class)
                .satisfies(e -> {
                    EmbeddingException ex = (EmbeddingException) e;
                    assertThat(ex.getCategory()).isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
                    assertThat(ex.isRetryable()).isTrue();
                });
    }

    private SemanticMemoryProperties localProps(int port) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantApiKey("qdrant-key");
        p.setEmbeddingProvider("local");
        p.setEmbeddingBaseUrl("http://127.0.0.1:" + port + "/v1");
        p.setEmbeddingLocalAllowedOrigins("http://127.0.0.1:" + port);
        p.setEmbeddingModel("intfloat/multilingual-e5-small");
        p.setVectorDimensions(4);
        return p;
    }

    @Test
    void enforcesStrictEndpointAllowlistAndNeverLeaksServiceAuthOrFollowsRedirects() throws Exception {
        // Approved internal Docker endpoint validates cleanly.
        assertThat(LocalEmbeddingProvider.validateTrustedEndpoint(
                "http://local-embedding-service:8087/v1", "http://local-embedding-service:8087").toString())
                .isEqualTo("http://local-embedding-service:8087/v1/embeddings");

        // External default HTTPS, external HTTP, user-info, unexpected port, query, fragment, malformed URL all rejected.
        String[] rejected = new String[]{
                "https://integrate.api.nvidia.com/v1",
                "http://evil.example.com:8087/v1",
                "http://user:pass@local-embedding-service:8087/v1",
                "http://local-embedding-service:9999/v1",
                "http://local-embedding-service:8087/v1?x=1",
                "http://local-embedding-service:8087/v1#frag",
                "ftp://local-embedding-service:8087/v1",
                "://malformed"
        };
        for (String url : rejected) {
            assertThatThrownBy(() -> LocalEmbeddingProvider.validateTrustedEndpoint(
                    url, "http://local-embedding-service:8087"))
                    .isInstanceOf(EmbeddingException.class)
                    .satisfies(e -> assertThat(((EmbeddingException) e).getCategory())
                            .isEqualTo(EmbeddingException.ErrorCategory.CONFIGURATION));
        }

        // Plain HTTP to remote host rejected even if erroneously placed in allowlist.
        assertThatThrownBy(() -> LocalEmbeddingProvider.validateTrustedEndpoint(
                "http://remote.example.com:8087/v1", "http://remote.example.com:8087"))
                .isInstanceOf(EmbeddingException.class);

        // Explicit HTTPS remote origin works only when explicitly allowlisted.
        assertThat(LocalEmbeddingProvider.validateTrustedEndpoint(
                "https://embed.internal.example/v1", "https://embed.internal.example:443").toString())
                .isEqualTo("https://embed.internal.example/v1/embeddings");

        // Unallowlisted spy server MUST receive zero requests (X-Service-Auth never sent).
        java.util.concurrent.atomic.AtomicInteger spyCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer spy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        spy.createContext("/v1/embeddings", ex -> {
            spyCalls.incrementAndGet();
            sendJson(ex, 200, "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[1,0,0,0]}]}");
        });
        spy.start();
        try {
            SemanticMemoryProperties untrusted = localProps(spy.getAddress().getPort());
            untrusted.setEmbeddingLocalAllowedOrigins("http://local-embedding-service:8087");
            LocalEmbeddingProvider p = new LocalEmbeddingProvider(untrusted, TOKEN);
            assertThat(p.isAvailable()).isFalse();
            assertThatThrownBy(() -> p.embedPassage("secret text"))
                    .isInstanceOf(EmbeddingException.class);
            assertThat(spyCalls.get()).isZero();
        } finally {
            spy.stop(0);
        }

        // Redirect from allowlisted server to second origin MUST NOT forward X-Service-Auth.
        java.util.concurrent.atomic.AtomicInteger redirectTargetCalls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer target = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        target.createContext("/", ex -> {
            redirectTargetCalls.incrementAndGet();
            sendJson(ex, 200, "{\"model\":\"intfloat/multilingual-e5-small\",\"data\":[{\"embedding\":[1,0,0,0]}]}");
        });
        target.start();
        try {
            int redirectPort = startServer(ex -> {
                ex.getResponseHeaders().set("Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/stolen");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            LocalEmbeddingProvider p = new LocalEmbeddingProvider(localProps(redirectPort), TOKEN);
            assertThatThrownBy(() -> p.embedPassage("secret text"))
                    .isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("HTTP 302");
            assertThat(redirectTargetCalls.get()).isZero();
        } finally {
            target.stop(0);
        }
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
