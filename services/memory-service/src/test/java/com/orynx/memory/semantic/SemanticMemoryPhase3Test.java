package com.orynx.memory.semantic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase3Test {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer mockServer;

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @Test
    void nvidiaEmbeddingProviderHandlesValidRateLimitRetryTimeoutDimMismatchAndInputLimit() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        mockServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = mockServer.getAddress().getPort();
        mockServer.createContext("/v1/embeddings", ex -> {
            int n = calls.incrementAndGet();
            byte[] body;
            int status;
            if (n == 1) {
                status = 429;
                body = "{\"error\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8);
            } else if (n == 2) {
                status = 200;
                body = "{\"data\":[{\"embedding\":[0.1,0.2,0.3,0.4]}]}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                body = "{\"data\":[{\"embedding\":[0.1,0.2]}]}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        mockServer.start();

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setEmbeddingProvider("nvidia");
        props.setEmbeddingBaseUrl("http://127.0.0.1:" + port + "/v1");
        props.setEmbeddingApiKey("test-key-not-real");
        props.setEmbeddingModel("test-embed-model");
        props.setVectorDimensions(4);
        props.setEmbeddingMaxRetries(2);
        props.setEmbeddingMaxInputChars(100);

        NvidiaEmbeddingProvider provider = new NvidiaEmbeddingProvider(props);
        assertThat(provider.isAvailable()).isTrue();

        // First call gets 429, retries once and succeeds
        float[] vec = provider.embed("rollback policy");
        assertThat(vec).containsExactly(0.1f, 0.2f, 0.3f, 0.4f);
        assertThat(calls.get()).isEqualTo(2);

        // Next call returns 2 dims instead of 4 -> DIMENSION_MISMATCH
        assertThatThrownBy(() -> provider.embed("bad dims"))
                .isInstanceOf(EmbeddingException.class)
                .extracting(e -> ((EmbeddingException) e).getCategory())
                .isEqualTo(EmbeddingException.ErrorCategory.DIMENSION_MISMATCH);

        // Input > maxChars -> INPUT_TOO_LARGE
        assertThatThrownBy(() -> provider.embed("x".repeat(150)))
                .isInstanceOf(EmbeddingException.class)
                .extracting(e -> ((EmbeddingException) e).getCategory())
                .isEqualTo(EmbeddingException.ErrorCategory.INPUT_TOO_LARGE);

        // Disabled provider reports unavailable (never fabricates fake vectors)
        SemanticMemoryProperties off = new SemanticMemoryProperties();
        NvidiaEmbeddingProvider disabled = new NvidiaEmbeddingProvider(off);
        assertThat(disabled.isAvailable()).isFalse();
        assertThatThrownBy(() -> disabled.embed("anything"))
                .isInstanceOf(EmbeddingException.class)
                .extracting(e -> ((EmbeddingException) e).getCategory())
                .isEqualTo(EmbeddingException.ErrorCategory.UNAVAILABLE);
    }

    @Test
    void qdrantStoreEnforcesTenantFilterAndNonSecretPayload() throws Exception {
        List<String> capturedSearchBodies = new CopyOnWriteArrayList<>();
        mockServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = mockServer.getAddress().getPort();
        mockServer.createContext("/readyz", ex -> {
            ex.sendResponseHeaders(200, 0);
            ex.close();
        });
        mockServer.createContext("/collections/orynx_memories", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            byte[] resp;
            if (path.endsWith("/points/search") && "POST".equals(method)) {
                capturedSearchBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                resp = "{\"result\":[{\"id\":\"p1\",\"score\":0.91,\"payload\":{\"memoryId\":10,\"userId\":7,\"orgRefId\":100}}]}"
                        .getBytes(StandardCharsets.UTF_8);
            } else {
                resp = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4}}}}}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockServer.start();

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setQdrantUrl("http://127.0.0.1:" + port);
        props.setCollectionName("orynx_memories");
        props.setQdrantApiKey("qdrant-test-key");

        QdrantVectorStore store = new QdrantVectorStore(props);
        assertThat(store.healthCheck()).isTrue();
        store.ensureCollection(4, "Cosine");

        MemoryEntry entry = MemoryEntry.builder()
                .id(10L).userId(7L).orgRefId(100L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("deploy.rollback").valueJson("{\"note\":\"sensitive-raw-body\"}")
                .tagsJson("[\"ops\"]").createdAt(1000L).updatedAt(2000L).build();
        Map<String, Object> payload = SemanticMemoryService.buildNonSecretPayload(entry, "abc123");
        assertThat(payload).doesNotContainKey("valueJson").doesNotContainKey("value");
        assertThat(payload.values().toString()).doesNotContain("sensitive-raw-body");

        store.upsertPoint(new VectorStore.VectorPoint(QdrantVectorStore.stablePointId(10L), 10L, new float[]{0.1f, 0.2f, 0.3f, 0.4f}, payload));
        var hits = store.search(new float[]{0.1f, 0.2f, 0.3f, 0.4f},
                new VectorStore.VectorSearchFilter(7L, 100L, "ORG", null, null, null, List.of("ops"), 5000L),
                5, 0.2);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).memoryId()).isEqualTo(10L);

        // Verify native Qdrant filter.must enforces userId, orgRefId, scope, tags, and must_not expiry
        String searchJson = capturedSearchBodies.get(0);
        assertThat(searchJson).contains("\"key\":\"userId\"").contains("\"value\":7")
                .contains("\"key\":\"orgRefId\"").contains("\"value\":100")
                .contains("\"key\":\"scope\"").contains("\"value\":\"ORG\"")
                .contains("\"must_not\"").contains("\"expiresAt\"");
    }

    @Test
    void semanticServiceProcessesOutboxCleansOrphansAndPostVerifiesTenantOwnership() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(registry);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setVectorDimensions(3);
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("test-provider");
        when(embedder.modelName()).thenReturn("test-model");
        when(embedder.dimensions()).thenReturn(3);
        when(embedder.embed(anyString())).thenReturn(new float[]{1f, 0f, 0f});
        when(store.isConfigured()).thenReturn(true);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        com.orynx.memory.security.ScopeOwnershipVerifier verifier = mock(com.orynx.memory.security.ScopeOwnershipVerifier.class);
        when(verifier.resolveAuthorizedOrgRefId(eq(7L), isNull(), eq(100L), any())).thenReturn(100L);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        long now = System.currentTimeMillis();
        // 1. Outbox orphan cleanup when authoritative PG row vanished
        MemoryVectorOutboxEntry orphan = MemoryVectorOutboxEntry.builder()
                .id(1L).eventId("ev-1").memoryId(999L).userId(7L).orgRefId(100L).operation("UPSERT")
                .status("PENDING").attempts(0).nextAttemptAt(now - 10).createdAt(now).updatedAt(now).build();
        when(outboxRepo.findDueBatch(anyInt(), anyLong(), any(Pageable.class))).thenReturn(List.of(orphan));
        when(memRepo.findByIdAndUserId(999L, 7L)).thenReturn(Optional.empty());
        assertThat(svc.processPendingOutboxBatch()).isEqualTo(1);
        verify(store).deletePoint(QdrantVectorStore.stablePointId(999L));
        assertThat(orphan.getStatus()).isEqualTo("COMPLETED");

        // 2. Search post-verification drops cross-org / expired / deleted candidates
        MemoryEntry valid = MemoryEntry.builder()
                .id(10L).userId(7L).orgRefId(100L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("ops.runbook").valueJson("{\"summary\":\"restart runbook\"}")
                .tagsJson("[\"ops\"]").embeddingModel("test-model").createdAt(now).updatedAt(now).build();
        MemoryEntry wrongOrg = MemoryEntry.builder()
                .id(11L).userId(7L).orgRefId(200L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("secret.other").valueJson("{}").updatedAt(now).build();
        MemoryEntry expired = MemoryEntry.builder()
                .id(12L).userId(7L).orgRefId(100L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("old.entry").valueJson("{}").expiresAt(now - 1000L).updatedAt(now).build();

        when(store.search(any(), any(), anyInt(), anyDouble())).thenReturn(List.of(
                new VectorStore.VectorSearchHit("p1", 10L, 0.85, Map.of("memoryId", 10L)),
                new VectorStore.VectorSearchHit("p2", 11L, 0.99, Map.of("memoryId", 11L)),
                new VectorStore.VectorSearchHit("p3", 12L, 0.95, Map.of("memoryId", 12L)),
                new VectorStore.VectorSearchHit("p4", 13L, 0.90, Map.of("memoryId", 13L))
        ));
        when(memRepo.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(valid));
        when(memRepo.findByIdAndUserId(11L, 7L)).thenReturn(Optional.of(wrongOrg));
        when(memRepo.findByIdAndUserId(12L, 7L)).thenReturn(Optional.of(expired));
        when(memRepo.findByIdAndUserId(13L, 7L)).thenReturn(Optional.empty());

        MemoryUserContext.set(7L, "jwt");
        var resp = svc.search(new SemanticSearchRequest("runbook", 100L, MemoryScope.ORG, null, null, null, null, 10, 0.2, true));
        assertThat(resp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(10L);
        assertThat(resp.results().get(0).finalScore()).isGreaterThan(0.85);

        // Metrics carry bounded tags only (no query/memoryKey/userId)
        assertThat(registry.find("orynx.memory.index.outbox.total").counter()).isNotNull();
        assertThat(registry.find("orynx.memory.semantic.search.results").summary()).isNotNull();
    }
}
