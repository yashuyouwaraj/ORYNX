package com.orynx.memory.semantic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.dto.UpsertMemoryRequest;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import com.orynx.memory.service.MemoryService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Deterministic non-Docker end-to-end semantic memory lifecycle suite:
 * MemoryService -> MemoryVectorOutbox -> MemoryVectorOutboxScheduler ->
 * EmbeddingProvider (passage/query) -> QdrantVectorStore (stateful mock HTTP) ->
 * SemanticMemoryService.search -> PostgreSQL post-verification & metrics.
 */
class SemanticMemoryEndToEndLifecycleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer qdrantServer;
    private Map<String, JsonNode> qdrantPoints;
    private boolean collectionExists;
    private List<String> embedModes;

    private Map<Long, MemoryEntry> memoryDb;
    private Map<Long, MemoryVectorOutboxEntry> outboxDb;
    private AtomicLong memorySeq;
    private AtomicLong outboxSeq;

    private MemoryService memoryService;
    private SemanticMemoryService semanticService;
    private MemoryVectorOutboxScheduler scheduler;
    private SimpleMeterRegistry meterRegistry;
    private ScopeOwnershipVerifier verifier;

    @BeforeEach
    void setUp() throws Exception {
        qdrantPoints = new ConcurrentHashMap<>();
        collectionExists = false;
        embedModes = new CopyOnWriteArrayList<>();

        memoryDb = new ConcurrentHashMap<>();
        outboxDb = new ConcurrentHashMap<>();
        memorySeq = new AtomicLong(1L);
        outboxSeq = new AtomicLong(1L);

        qdrantServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = qdrantServer.getAddress().getPort();
        qdrantServer.createContext("/collections/orynx_memories", this::handleQdrant);
        qdrantServer.start();

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setIndexerEnabled(true);
        props.setQdrantUrl("http://127.0.0.1:" + port);
        props.setQdrantApiKey("e2e-test-qdrant-key");
        props.setCollectionName("orynx_memories");
        props.setVectorDimensions(4);
        props.setOutboxBatchSize(20);
        props.setOutboxMaxAttempts(5);
        props.setAllowedOrgRefIds(List.of("10", "20"));

        MemoryEntryRepository memoryRepo = mock(MemoryEntryRepository.class);
        when(memoryRepo.save(any(MemoryEntry.class))).thenAnswer(inv -> {
            MemoryEntry e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(memorySeq.getAndIncrement());
            }
            memoryDb.put(e.getId(), e);
            return e;
        });
        when(memoryRepo.saveAndFlush(any(MemoryEntry.class))).thenAnswer(inv -> {
            MemoryEntry e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(memorySeq.getAndIncrement());
            }
            memoryDb.put(e.getId(), e);
            return e;
        });
        when(memoryRepo.findByUserIdAndScopeAndScopeKeyAndMemoryKey(anyLong(), any(), anyString(), anyString()))
                .thenAnswer(inv -> memoryDb.values().stream()
                        .filter(e -> Objects.equals(e.getUserId(), inv.getArgument(0))
                                && e.getScope() == inv.getArgument(1)
                                && Objects.equals(e.getScopeKey(), inv.getArgument(2))
                                && Objects.equals(e.getMemoryKey(), inv.getArgument(3)))
                        .findFirst());
        when(memoryRepo.findByIdAndUserId(anyLong(), anyLong())).thenAnswer(inv -> {
            MemoryEntry e = memoryDb.get(inv.getArgument(0));
            return (e != null && Objects.equals(e.getUserId(), inv.getArgument(1)))
                    ? Optional.of(e) : Optional.empty();
        });
        doAnswer(inv -> {
            MemoryEntry e = inv.getArgument(0);
            memoryDb.remove(e.getId());
            return null;
        }).when(memoryRepo).delete(any(MemoryEntry.class));

        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        when(outboxRepo.save(any(MemoryVectorOutboxEntry.class))).thenAnswer(inv -> {
            MemoryVectorOutboxEntry o = inv.getArgument(0);
            if (o.getId() == null) {
                o.setId(outboxSeq.getAndIncrement());
            }
            outboxDb.put(o.getId(), o);
            return o;
        });
        when(outboxRepo.findDueBatch(anyInt(), anyLong(), any(Pageable.class))).thenAnswer(inv -> {
            int maxAttempts = inv.getArgument(0);
            long now = inv.getArgument(1);
            return outboxDb.values().stream()
                    .filter(o -> ("PENDING".equals(o.getStatus()) || "FAILED".equals(o.getStatus()))
                            && (o.getAttempts() != null ? o.getAttempts() : 0) < maxAttempts
                            && (o.getNextAttemptAt() != null ? o.getNextAttemptAt() : 0L) <= now)
                    .sorted(Comparator.comparingLong(MemoryVectorOutboxEntry::getId))
                    .toList();
        });

        EmbeddingProvider embedder = new EmbeddingProvider() {
            @Override public boolean isAvailable() { return true; }
            @Override public String providerName() { return "deterministic-test"; }
            @Override public String modelName() { return "det-embed-4d"; }
            @Override public int dimensions() { return 4; }
            @Override public float[] embed(String text) { return vec(text); }
            @Override public float[] embedPassage(String text) { embedModes.add("passage"); return vec(text); }
            @Override public float[] embedQuery(String text) { embedModes.add("query"); return vec(text); }
            @Override public List<float[]> embedBatch(List<String> texts) { return texts.stream().map(this::embed).toList(); }
            private float[] vec(String text) {
                String lower = text == null ? "" : text.toLowerCase(Locale.ROOT);
                if (lower.contains("rollback")) return new float[]{1f, 0f, 0f, 0f};
                if (lower.contains("deploy")) return new float[]{0f, 1f, 0f, 0f};
                return new float[]{0f, 0f, 1f, 0f};
            }
        };

        meterRegistry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(meterRegistry);
        QdrantVectorStore qdrantStore = new QdrantVectorStore(props);

        verifier = mock(ScopeOwnershipVerifier.class);
        when(verifier.ownsWorkflow(anyLong(), anyLong(), any())).thenReturn(true);
        when(verifier.ownsExecution(anyLong(), anyLong(), any(), any())).thenReturn(true);
        when(verifier.ownsAgent(anyLong(), anyString(), anyBoolean(), any())).thenReturn(true);

        semanticService = new SemanticMemoryService(memoryRepo, outboxRepo, embedder, qdrantStore, props, metrics);
        ReflectionTestUtils.setField(semanticService, "ownershipVerifier", verifier);

        memoryService = new MemoryService(memoryRepo, verifier, metrics);
        ReflectionTestUtils.setField(memoryService, "semanticMemoryService", semanticService);

        scheduler = new MemoryVectorOutboxScheduler(semanticService);
    }

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
        if (qdrantServer != null) {
            qdrantServer.stop(0);
            qdrantServer = null;
        }
    }

    @Test
    void fullCreateIndexSearchDeleteAndExpirationLifecycleWithBoundedMetrics() {
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), eq("org-10"), isNull(), any())).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), any(), eq(10L), any())).thenReturn(10L);
        when(verifier.filterAuthorizedOrgRefIds(eq(1L), anySet(), any())).thenReturn(Set.of(10L));

        // 1. Create memory -> outbox UPSERT created
        MemoryUserContext.set(1L, "tok-1");
        var created = memoryService.upsert(upsertReq("ops.rollback", "rollback blue-green runbook", "org-10", null));
        long memId = created.entry().getId();
        assertThat(outboxDb.values()).hasSize(1);
        assertThat(outboxDb.values().iterator().next().getOperation()).isEqualTo("UPSERT");

        // 2. Drain outbox -> embedPassage -> Qdrant upsert -> COMPLETED
        scheduler.drainOutbox();
        assertThat(collectionExists).isTrue();
        assertThat(qdrantPoints).containsKey(QdrantVectorStore.stablePointId(memId));
        assertThat(embedModes).containsExactly("passage");
        assertThat(outboxDb.values().iterator().next().getStatus()).isEqualTo("COMPLETED");
        assertThat(qdrantPoints.get(QdrantVectorStore.stablePointId(memId)).path("payload").has("value")).isFalse();

        // 3. Semantic search -> embedQuery -> returns memory
        var hit = semanticService.search(new SemanticSearchRequest(
                "rollback policy", 10L, null, null, null, null, null, 5, 0.5, false));
        assertThat(hit.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(memId);
        assertThat(embedModes).containsExactly("passage", "query");

        // 4. Delete memory -> outbox DELETE -> drain -> removed from Qdrant & search
        memoryService.delete(memId);
        scheduler.drainOutbox();
        assertThat(qdrantPoints).doesNotContainKey(QdrantVectorStore.stablePointId(memId));
        var afterDelete = semanticService.search(new SemanticSearchRequest(
                "rollback policy", 10L, null, null, null, null, null, 5, 0.5, false));
        assertThat(afterDelete.results()).isEmpty();

        // 5. Verify bounded metric tags (zero high-cardinality identifiers)
        for (Meter m : meterRegistry.getMeters()) {
            assertThat(m.getId().getTags())
                    .extracting(t -> t.getKey())
                    .doesNotContain("userId", "orgRefId", "memoryKey", "query", "memoryId");
        }
    }

    @Test
    void fourQuadrantTenantIsolationAndRevokedSuspendedAndLegacyNullOrg() {
        // User 1 in Org 10 (active) and Org 20 (revoked later); User 2 in Org 10 and Org 20.
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), eq("org-10"), isNull(), any())).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), eq("org-20"), isNull(), any())).thenReturn(20L);
        when(verifier.resolveAuthorizedOrgRefId(eq(2L), eq("org-10"), isNull(), any())).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(eq(2L), eq("org-20"), isNull(), any())).thenReturn(20L);
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), any(), eq(10L), any())).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), any(), eq(20L), any())).thenReturn(20L);
        when(verifier.resolveAuthorizedOrgRefId(eq(2L), any(), eq(10L), any())).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(eq(2L), any(), eq(20L), any())).thenReturn(20L);

        MemoryUserContext.set(1L, "tok-1");
        long u1o10 = memoryService.upsert(upsertReq("u1.o10", "rollback alpha", "org-10", null)).entry().getId();
        long u1o20 = memoryService.upsert(upsertReq("u1.o20", "rollback beta", "org-20", null)).entry().getId();
        long u1Null = memoryService.upsert(upsertReq("u1.legacy", "rollback legacy", null, null)).entry().getId();
        long u1Expired = memoryService.upsert(upsertReq("u1.exp", "rollback old", "org-10", 1L)).entry().getId();

        MemoryUserContext.set(2L, "tok-2");
        long u2o10 = memoryService.upsert(upsertReq("u2.o10", "rollback gamma", "org-10", null)).entry().getId();
        long u2o20 = memoryService.upsert(upsertReq("u2.o20", "rollback delta", "org-20", null)).entry().getId();

        // Force expired row in DB for PG post-verification check
        memoryDb.get(u1Expired).setExpiresAt(System.currentTimeMillis() - 5_000L);
        scheduler.drainOutbox();

        // Revoke User 1 access to Org 20 (suspended/revoked)
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), any(), eq(20L), any()))
                .thenThrow(new UnauthorizedException("revoked"));
        when(verifier.filterAuthorizedOrgRefIds(eq(1L), anySet(), any())).thenReturn(Set.of(10L));

        // User 1 explicit Org 10 -> only u1o10 (expired u1Expired excluded, User 2 excluded)
        MemoryUserContext.set(1L, "tok-1");
        var u1Org10Res = semanticService.search(new SemanticSearchRequest(
                "rollback", 10L, null, null, null, null, null, 10, 0.5, false));
        assertThat(u1Org10Res.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(u1o10);

        // User 1 explicit Org 20 -> denied
        assertThatThrownBy(() -> semanticService.search(new SemanticSearchRequest(
                "rollback", 20L, null, null, null, null, null, 10, 0.5, false)))
                .isInstanceOf(UnauthorizedException.class);

        // User 1 null orgRefId resolving to active allowlisted Org 10 -> only u1o10
        when(verifier.resolveAuthorizedOrgRefId(eq(1L), isNull(), isNull(), any())).thenReturn(10L);
        var u1NullRes = semanticService.search(new SemanticSearchRequest(
                "rollback", null, null, null, null, null, null, 10, 0.5, false));
        assertThat(u1NullRes.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(u1o10);

        // User 2 Org 20 -> only u2o20
        MemoryUserContext.set(2L, "tok-2");
        var u2Org20Res = semanticService.search(new SemanticSearchRequest(
                "rollback", 20L, null, null, null, null, null, 10, 0.5, false));
        assertThat(u2Org20Res.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(u2o20);
        assertThat(u2Org20Res.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .doesNotContain(u1o10, u1o20, u1Null, u2o10);
    }

    private void handleQdrant(HttpExchange ex) throws IOException {
        String apiKey = ex.getRequestHeaders().getFirst("api-key");
        if (!"e2e-test-qdrant-key".equals(apiKey)) {
            sendJson(ex, 401, "{\"status\":{\"error\":\"Unauthorized\"}}");
            return;
        }
        String path = ex.getRequestURI().getPath();
        String method = ex.getRequestMethod();
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        if (path.endsWith("/index")) {
            sendJson(ex, 200, "{\"result\":true}");
            return;
        }
        if (path.equals("/collections/orynx_memories")) {
            if ("GET".equalsIgnoreCase(method)) {
                if (!collectionExists) {
                    sendJson(ex, 404, "{\"status\":{\"error\":\"Not found\"}}");
                } else {
                    sendJson(ex, 200, "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4,\"distance\":\"Cosine\"}}}}}");
                }
                return;
            }
            if ("PUT".equalsIgnoreCase(method)) {
                collectionExists = true;
                sendJson(ex, 200, "{\"result\":true}");
                return;
            }
        }
        if (path.endsWith("/points") && "PUT".equalsIgnoreCase(method)) {
            JsonNode points = MAPPER.readTree(raw).path("points");
            for (JsonNode p : points) {
                qdrantPoints.put(p.path("id").asText(), p);
            }
            sendJson(ex, 200, "{\"result\":true}");
            return;
        }
        if (path.endsWith("/points/delete") && "POST".equalsIgnoreCase(method)) {
            JsonNode ids = MAPPER.readTree(raw).path("points");
            for (JsonNode id : ids) {
                qdrantPoints.remove(id.asText());
            }
            sendJson(ex, 200, "{\"result\":true}");
            return;
        }
        if (path.endsWith("/points/search") && "POST".equalsIgnoreCase(method)) {
            JsonNode req = MAPPER.readTree(raw);
            Long filterUserId = null;
            Long filterOrgRefId = null;
            for (JsonNode cond : req.path("filter").path("must")) {
                if ("userId".equals(cond.path("key").asText())) {
                    filterUserId = cond.path("match").path("value").asLong();
                } else if ("orgRefId".equals(cond.path("key").asText())) {
                    filterOrgRefId = cond.path("match").path("value").asLong();
                }
            }
            List<Map<String, Object>> results = new ArrayList<>();
            for (Map.Entry<String, JsonNode> e : qdrantPoints.entrySet()) {
                JsonNode payload = e.getValue().path("payload");
                if (filterUserId != null && payload.path("userId").asLong(-1L) != filterUserId) {
                    continue;
                }
                if (filterOrgRefId != null && (!payload.has("orgRefId") || payload.path("orgRefId").asLong(-1L) != filterOrgRefId)) {
                    continue;
                }
                results.add(Map.of("id", e.getKey(), "score", 0.99, "payload", MAPPER.convertValue(payload, Map.class)));
            }
            sendJson(ex, 200, MAPPER.writeValueAsString(Map.of("result", results)));
            return;
        }
        sendJson(ex, 404, "{}");
    }

    private static UpsertMemoryRequest upsertReq(String key, String text, String orgKey, Long ttlSeconds) {
        UpsertMemoryRequest r = new UpsertMemoryRequest();
        r.setScope(MemoryScope.ORG);
        r.setScopeKey(orgKey != null ? orgKey : "default");
        r.setOrgKey(orgKey);
        r.setMemoryKey(key);
        r.setValue(Map.of("summary", text));
        r.setTags(List.of("ops"));
        r.setTtlSeconds(ttlSeconds);
        return r;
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
