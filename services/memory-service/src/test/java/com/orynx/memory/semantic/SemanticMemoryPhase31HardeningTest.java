package com.orynx.memory.semantic;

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
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase31HardeningTest {

    private HttpServer mockQdrant;

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
        if (mockQdrant != null) {
            mockQdrant.stop(0);
        }
    }

    @Test
    void authoritativeOrgPropagationPersistsAndRejectsSpoofedOrCrossOrgOverwrite() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);
        SemanticMemoryService semanticSvc = mock(SemanticMemoryService.class);

        MemoryService svc = new MemoryService(memRepo, verifier, null);
        ReflectionTestUtils.setField(svc, "semanticMemoryService", semanticSvc);

        when(verifier.ownsWorkflow(7L, 50L, "jwt")).thenReturn(true);
        when(verifier.resolveWorkflowOrgRefId(7L, 50L, "jwt")).thenReturn(100L);
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-b", null, "jwt")).thenReturn(200L);
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-susp", null, "jwt"))
                .thenThrow(new UnauthorizedException("Organization is suspended"));
        when(memRepo.findByUserIdAndScopeAndScopeKeyAndMemoryKey(anyLong(), any(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(memRepo.saveAndFlush(any(MemoryEntry.class))).thenAnswer(inv -> {
            MemoryEntry e = inv.getArgument(0);
            if (e.getId() == null) e.setId(42L);
            return e;
        });

        MemoryUserContext.set(7L, "jwt");

        // 1. WORKFLOW scope derives orgRefId=100 authoritatively and enqueues matching outbox row
        var res = svc.upsert(UpsertMemoryRequest.builder()
                .scope(MemoryScope.WORKFLOW).scopeKey("50").memoryKey("plan.summary")
                .value(Map.of("ok", true)).build());
        assertThat(res.entry().getOrgRefId()).isEqualTo(100L);
        verify(semanticSvc).enqueueIndexOperation(argThat(e -> Long.valueOf(100L).equals(e.getOrgRefId())), eq("UPSERT"));

        // 2. Spoofed orgKey conflicting with workflow's orgRefId=100 -> rejected
        assertThatThrownBy(() -> svc.upsert(UpsertMemoryRequest.builder()
                .scope(MemoryScope.WORKFLOW).scopeKey("50").orgKey("org-b").memoryKey("plan.summary")
                .value(Map.of("ok", true)).build()))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("does not match");

        // 3. Suspended orgKey on ORG scope -> rejected
        assertThatThrownBy(() -> svc.upsert(UpsertMemoryRequest.builder()
                .scope(MemoryScope.ORG).scopeKey("default").orgKey("org-susp").memoryKey("org.note")
                .value(Map.of("ok", true)).build()))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("suspended");

        // 4. Existing memory owned by orgRefId=200 cannot be overwritten by orgRefId=100
        when(memRepo.findByUserIdAndScopeAndScopeKeyAndMemoryKey(7L, MemoryScope.WORKFLOW, "50", "plan.summary"))
                .thenReturn(Optional.of(MemoryEntry.builder().id(99L).userId(7L).orgRefId(200L)
                        .scope(MemoryScope.WORKFLOW).scopeKey("50").memoryKey("plan.summary").valueJson("{}").build()));
        assertThatThrownBy(() -> svc.upsert(UpsertMemoryRequest.builder()
                .scope(MemoryScope.WORKFLOW).scopeKey("50").memoryKey("plan.summary")
                .value(Map.of("overwrite", true)).build()))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageContaining("Cross-organization");

        // 5. Legacy ORG/default without orgKey stays orgRefId=null
        when(memRepo.findByUserIdAndScopeAndScopeKeyAndMemoryKey(7L, MemoryScope.ORG, "default", "legacy.k"))
                .thenReturn(Optional.empty());
        var legacy = svc.upsert(UpsertMemoryRequest.builder()
                .scope(MemoryScope.ORG).scopeKey("default").memoryKey("legacy.k")
                .value(Map.of("legacy", true)).build());
        assertThat(legacy.entry().getOrgRefId()).isNull();
    }

    @Test
    void configurationValidationFailsFastOnInvalidCombinations() {
        // Default disabled passes even with unset model/dims
        new SemanticMemoryProperties().validateConfiguration();

        SemanticMemoryProperties idxOnly = new SemanticMemoryProperties();
        idxOnly.setIndexerEnabled(true);
        assertThatThrownBy(idxOnly::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("enabled=true");

        SemanticMemoryProperties noKey = new SemanticMemoryProperties();
        noKey.setEnabled(true);
        noKey.setQdrantApiKey("   ");
        assertThatThrownBy(noKey::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QDRANT_API_KEY");

        SemanticMemoryProperties noDims = new SemanticMemoryProperties();
        noDims.setEnabled(true);
        noDims.setQdrantApiKey("test-qdrant-key");
        noDims.setEmbeddingProvider("nvidia");
        noDims.setEmbeddingApiKey("k");
        noDims.setEmbeddingModel("m");
        noDims.setVectorDimensions(0);
        assertThatThrownBy(noDims::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ORYNX_EMBED_DIMENSIONS");

        SemanticMemoryProperties badDist = new SemanticMemoryProperties();
        badDist.setEnabled(true);
        badDist.setQdrantApiKey("test-qdrant-key");
        badDist.setDistance("Manhattan");
        assertThatThrownBy(badDist::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cosine");

        SemanticMemoryProperties badPoll = new SemanticMemoryProperties();
        badPoll.setEnabled(true);
        badPoll.setQdrantApiKey("test-qdrant-key");
        badPoll.setOutboxPollIntervalMs(100L);
        assertThatThrownBy(badPoll::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(">= 500");
    }

    @Test
    void qdrantCollectionChecksDistanceAndDimsAndCreatesPayloadIndexes() throws Exception {
        List<String> indexPaths = new CopyOnWriteArrayList<>();
        String[] collectionResp = new String[]{
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4,\"distance\":\"Cosine\"}}}}}"
        };

        mockQdrant = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = mockQdrant.getAddress().getPort();
        mockQdrant.createContext("/collections/orynx_memories", ex -> {
            if (ex.getRequestURI().getPath().endsWith("/index")) {
                indexPaths.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            byte[] resp = collectionResp[0].getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockQdrant.start();

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setQdrantUrl("http://127.0.0.1:" + port);
        props.setCollectionName("orynx_memories");
        QdrantVectorStore store = new QdrantVectorStore(props);

        // Matching collection -> creates payload indexes cleanly
        store.ensureCollection(4, "Cosine");
        assertThat(indexPaths).hasSize(8);
        assertThat(indexPaths.toString()).contains("userId").contains("orgRefId").contains("expiresAt").contains("embeddingModel");

        // Distance mismatch -> CONFIGURATION error (refuses recreate)
        collectionResp[0] = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4,\"distance\":\"Dot\"}}}}}";
        assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("distance mismatch");

        // Dimension mismatch -> DIMENSION_MISMATCH error (refuses recreate)
        collectionResp[0] = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":1536,\"distance\":\"Cosine\"}}}}}";
        assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("dimension mismatch");
    }

    @Test
    void outboxUsesClaimLockOutsideTxTracksRetryAndLastSuccessAndBlocksSpoofedSearchOrg() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(registry);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setIndexerEnabled(true);
        props.setVectorDimensions(3);
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("test");
        when(embedder.modelName()).thenReturn("test-m");
        when(embedder.dimensions()).thenReturn(3);
        when(store.isConfigured()).thenReturn(true);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);
        ReflectionTestUtils.setField(svc, "transactionManager", txMgr);

        long now = System.currentTimeMillis();
        MemoryVectorOutboxEntry row = MemoryVectorOutboxEntry.builder()
                .id(1L).eventId("ev-claim").memoryId(10L).userId(7L).orgRefId(100L)
                .operation("UPSERT").status("PROCESSING").attempts(0).nextAttemptAt(now - 10)
                .claimGeneration(1L).createdAt(now).updatedAt(now).build();
        when(outboxRepo.recoverExpiredLeases(anyLong())).thenReturn(0);
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong())).thenReturn(List.of(row));
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 100L, null)).thenReturn(100L);
        when(outboxRepo.finalizeFailed(eq(1L), eq(1L), anyLong(), anyString(), anyLong())).thenReturn(1);
        when(outboxRepo.finalizeCompleted(eq(1L), eq(1L), anyLong())).thenReturn(1);
        when(memRepo.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(MemoryEntry.builder()
                .id(10L).userId(7L).orgRefId(100L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("k").valueJson("{}").createdAt(now).updatedAt(now).build()));

        // First run: transient embedding failure -> retry scheduled & retry counter incremented
        when(embedder.embedPassage(anyString())).thenThrow(new EmbeddingException(
                EmbeddingException.ErrorCategory.RATE_LIMITED, true, "429"));
        assertThat(svc.processPendingOutboxBatch()).isZero();
        verify(outboxRepo).claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong());
        verify(outboxRepo, never()).findDueBatch(anyInt(), anyLong(), any());
        assertThat(row.getStatus()).isEqualTo("FAILED");
        assertThat(registry.find("orynx.memory.index.retries.total").counter().count()).isEqualTo(1.0);

        // Second run: succeeds -> updates last_success_timestamp_seconds gauge
        doReturn(new float[]{1f, 0f, 0f}).when(embedder).embedPassage(anyString());
        assertThat(svc.processPendingOutboxBatch()).isEqualTo(1);
        assertThat(row.getStatus()).isEqualTo("COMPLETED");
        assertThat(registry.find("orynx.memory.index.last_success_timestamp_seconds").gauge().value()).isGreaterThan(0.0);

        // Spoofed orgRefId on semantic search -> rejected before hitting Qdrant
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 999L, "jwt"))
                .thenThrow(new UnauthorizedException("Not a member"));
        MemoryUserContext.set(7L, "jwt");
        assertThatThrownBy(() -> svc.search(new SemanticSearchRequest("test", 999L, null, null, null, null, null, 5, 0.2, false)))
                .isInstanceOf(UnauthorizedException.class);
        verify(store, never()).search(any(), any(), anyInt(), anyDouble());

        // Scheduler wrapper handles exceptions gracefully
        MemoryVectorOutboxScheduler scheduler = new MemoryVectorOutboxScheduler(svc);
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong())).thenThrow(new RuntimeException("db down"));
        assertThatCode(scheduler::drainOutbox).doesNotThrowAnyException();
    }

    @Test
    void qdrantEnsureCollectionFailsFastOnUnauthorizedWithoutPut() throws Exception {
        java.util.concurrent.atomic.AtomicInteger putCalls = new java.util.concurrent.atomic.AtomicInteger();
        mockQdrant = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = mockQdrant.getAddress().getPort();
        mockQdrant.createContext("/collections/orynx_memories", ex -> {
            if ("PUT".equalsIgnoreCase(ex.getRequestMethod())) {
                putCalls.incrementAndGet();
            }
            ex.sendResponseHeaders(401, -1);
            ex.close();
        });
        mockQdrant.start();

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setQdrantUrl("http://127.0.0.1:" + port);
        props.setQdrantApiKey("invalid-key");
        props.setCollectionName("orynx_memories");
        QdrantVectorStore store = new QdrantVectorStore(props);

        assertThatThrownBy(() -> store.ensureCollection(4, "Cosine"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 401");
        assertThat(putCalls.get()).isZero();
    }
}
