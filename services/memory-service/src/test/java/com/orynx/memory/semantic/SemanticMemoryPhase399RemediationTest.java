package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase399RemediationTest {

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
    }

    @Test
    void reindexEnforcesAuthoritativeOrgAuthAndPaginatesOver100Rows() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setAllowedOrgRefIds(List.of("100"));
        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        // Unauthorized, cross-org, suspended, revoked, missing, ambiguous all fail closed with 0 enqueues.
        MemoryUserContext.set(7L, "jwt");
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 200L, "jwt"))
                .thenThrow(new UnauthorizedException("cross-org denied"));
        when(verifier.resolveAuthorizedOrgRefId(7L, "suspended", null, "jwt"))
                .thenThrow(new UnauthorizedException("org suspended"));
        when(verifier.resolveAuthorizedOrgRefId(7L, "revoked", null, "jwt"))
                .thenThrow(new UnauthorizedException("membership revoked"));
        when(verifier.resolveAuthorizedOrgRefId(7L, null, null, "jwt"))
                .thenReturn(null);

        assertThatThrownBy(() -> svc.reindexCurrentUser(null, 200L)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.reindexCurrentUser("suspended", null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.reindexCurrentUser("revoked", null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.reindexCurrentUser(null, null)).isInstanceOf(UnauthorizedException.class);
        verify(outboxRepo, never()).save(any());

        // Unavailable verifier fails closed.
        ReflectionTestUtils.setField(svc, "ownershipVerifier", null);
        assertThatThrownBy(() -> svc.reindexCurrentUser("org-a", 100L)).isInstanceOf(UnauthorizedException.class);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        // Authorized org with 105 rows across 2 pages plus 1 wrong-org row filtered out.
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-a", null, "jwt")).thenReturn(100L);
        List<MemoryEntry> page0 = new ArrayList<>();
        for (long i = 1; i <= 100; i++) {
            page0.add(entry(i, 7L, 100L));
        }
        List<MemoryEntry> page1 = List.of(
                entry(101L, 7L, 100L),
                entry(102L, 7L, 999L) // mixed ownership must never be enqueued
        );
        when(memRepo.findActiveByUserIdAndOrgRefId(eq(7L), eq(100L), anyLong(), eq(PageRequest.of(0, 100))))
                .thenReturn(new PageImpl<>(page0, PageRequest.of(0, 100), 102));
        when(memRepo.findActiveByUserIdAndOrgRefId(eq(7L), eq(100L), anyLong(), eq(PageRequest.of(1, 100))))
                .thenReturn(new PageImpl<>(page1, PageRequest.of(1, 100), 102));

        var res = svc.reindexCurrentUser("org-a", null);
        assertThat(res.queuedCount()).isEqualTo(101);
        verify(outboxRepo, times(101)).save(any());
    }

    @Test
    void statusEndpointStrictlyScopesCountsByUserAndAuthorizedOrg() {
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("local");
        when(embedder.modelName()).thenReturn("intfloat/multilingual-e5-small");
        when(embedder.dimensions()).thenReturn(384);
        when(store.healthCheck()).thenReturn(true);

        SemanticMemoryService svc = new SemanticMemoryService(
                mock(MemoryEntryRepository.class), outboxRepo, embedder, store, new SemanticMemoryProperties(), null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        when(verifier.resolveAuthorizedOrgRefId(1L, "org-a", null, "jwt-a")).thenReturn(10L);
        when(verifier.resolveAuthorizedOrgRefId(2L, "org-b", null, "jwt-b")).thenReturn(20L);
        when(verifier.resolveAuthorizedOrgRefId(1L, null, 20L, "jwt-a"))
                .thenThrow(new UnauthorizedException("forbidden"));
        when(verifier.resolveAuthorizedOrgRefId(1L, null, null, "jwt-a")).thenReturn(null);

        when(outboxRepo.countByUserIdAndOrgRefIdAndStatus(1L, 10L, "PENDING")).thenReturn(3L);
        when(outboxRepo.countByUserIdAndOrgRefIdAndStatus(1L, 10L, "PROCESSING")).thenReturn(1L);
        when(outboxRepo.countByUserIdAndOrgRefIdAndStatus(1L, 10L, "FAILED")).thenReturn(2L);
        when(outboxRepo.countByUserIdAndOrgRefIdAndStatus(1L, 10L, "DEAD_LETTER")).thenReturn(4L);
        when(outboxRepo.countByUserIdAndOrgRefIdAndStatus(1L, 10L, "COMPLETED")).thenReturn(15L);

        MemoryUserContext.set(1L, "jwt-a");
        var statusA = svc.getStatusForCurrentUser("org-a", null);
        assertThat(statusA.scopedOrgRefId()).isEqualTo(10L);
        assertThat(statusA.outboxPending()).isEqualTo(3L);
        assertThat(statusA.outboxDeadLetter()).isEqualTo(4L);
        assertThat(statusA.outboxCompleted()).isEqualTo(15L);
        assertThatThrownBy(() -> svc.getStatusForCurrentUser(null, 20L)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.getStatusForCurrentUser(null, null)).isInstanceOf(UnauthorizedException.class);

        // Org B sees only its own zero counts.
        MemoryUserContext.set(2L, "jwt-b");
        var statusB = svc.getStatusForCurrentUser("org-b", null);
        assertThat(statusB.scopedOrgRefId()).isEqualTo(20L);
        assertThat(statusB.outboxPending()).isZero();
        assertThat(statusB.outboxDeadLetter()).isZero();
        verify(outboxRepo, never()).countByStatus(anyString());
    }

    @Test
    void disabledStateSuppressesUpsertAndUnindexedDeleteButPreservesIndexedDelete() {
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        SemanticMemoryProperties disabled = new SemanticMemoryProperties();
        disabled.setEnabled(false);

        SemanticMemoryService svc = new SemanticMemoryService(
                mock(MemoryEntryRepository.class), outboxRepo,
                mock(EmbeddingProvider.class), mock(VectorStore.class), disabled, null);

        MemoryEntry unindexed = entry(1L, 7L, 10L);
        unindexed.setEmbeddingStatus("PENDING");
        svc.enqueueIndexOperation(unindexed, "UPSERT");
        svc.enqueueIndexOperation(unindexed, "DELETE");
        verify(outboxRepo, never()).save(any());

        MemoryEntry indexed = entry(2L, 7L, 10L);
        indexed.setEmbeddingStatus("INDEXED");
        indexed.setIndexedAt(System.currentTimeMillis());
        svc.enqueueIndexOperation(indexed, "DELETE");
        verify(outboxRepo, times(1)).save(argThat(o -> "DELETE".equals(o.getOperation()) && o.getMemoryId() == 2L));

        assertThat(svc.processPendingOutboxBatch()).isZero();
        verify(outboxRepo, never()).claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong());
    }

    @Test
    void deadLetterClassifiesNonRetryableExhaustionFencingAndAuthorizedReplay() {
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
        props.setOutboxMaxAttempts(3);
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(store.isConfigured()).thenReturn(true);
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 100L, null)).thenReturn(100L);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);
        ReflectionTestUtils.setField(svc, "transactionManager", txMgr);

        long now = System.currentTimeMillis();
        when(outboxRepo.recoverExpiredLeases(anyLong())).thenReturn(0);
        when(memRepo.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(entry(10L, 7L, 100L)));

        // 1. Non-retryable error goes straight to DEAD_LETTER (NON_RETRYABLE) with redacted diagnostics.
        MemoryVectorOutboxEntry nonRetry = MemoryVectorOutboxEntry.builder()
                .id(1L).eventId("e1").memoryId(10L).userId(7L).orgRefId(100L).operation("UPSERT")
                .status("PROCESSING").attempts(0).nextAttemptAt(now - 10).claimGeneration(1L)
                .createdAt(now).updatedAt(now).build();
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong())).thenReturn(List.of(nonRetry));
        when(outboxRepo.finalizeDeadLetter(eq(1L), eq(1L), eq("NON_RETRYABLE"), anyString(), anyLong())).thenReturn(1);
        when(embedder.embedPassage(anyString())).thenThrow(new EmbeddingException(
                EmbeddingException.ErrorCategory.INPUT_TOO_LARGE, false, "Bearer secret-tok-value rejected"));

        svc.processPendingOutboxBatch();
        assertThat(nonRetry.getStatus()).isEqualTo("DEAD_LETTER");
        assertThat(nonRetry.getFailureClassification()).isEqualTo("NON_RETRYABLE");
        assertThat(nonRetry.getLastError()).contains("[REDACTED]").doesNotContain("secret-tok-value");
        verify(outboxRepo, never()).finalizeFailed(eq(1L), anyLong(), anyLong(), anyString(), anyLong());

        // 2. Retryable error at attempt 2/3 (next=3 == maxAttempts) transitions to DEAD_LETTER (TERMINAL).
        MemoryVectorOutboxEntry exhausted = MemoryVectorOutboxEntry.builder()
                .id(2L).eventId("e2").memoryId(10L).userId(7L).orgRefId(100L).operation("UPSERT")
                .status("PROCESSING").attempts(2).nextAttemptAt(now - 10).claimGeneration(1L)
                .createdAt(now).updatedAt(now).build();
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong())).thenReturn(List.of(exhausted));
        when(outboxRepo.finalizeDeadLetter(eq(2L), eq(1L), eq("TERMINAL"), anyString(), anyLong())).thenReturn(1);
        doThrow(new EmbeddingException(EmbeddingException.ErrorCategory.TIMEOUT, true, "timeout"))
                .when(embedder).embedPassage(anyString());

        svc.processPendingOutboxBatch();
        assertThat(exhausted.getStatus()).isEqualTo("DEAD_LETTER");
        assertThat(exhausted.getFailureClassification()).isEqualTo("TERMINAL");

        // 3. Stale worker cannot overwrite dead-letter state (finalizeDeadLetter returns 0).
        MemoryVectorOutboxEntry stale = MemoryVectorOutboxEntry.builder()
                .id(3L).eventId("e3").memoryId(10L).userId(7L).orgRefId(100L).operation("UPSERT")
                .status("PROCESSING").attempts(2).nextAttemptAt(now - 10).claimGeneration(1L)
                .createdAt(now).updatedAt(now).build();
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong())).thenReturn(List.of(stale));
        when(outboxRepo.finalizeDeadLetter(eq(3L), eq(1L), anyString(), anyString(), anyLong())).thenReturn(0);
        svc.processPendingOutboxBatch();
        assertThat(stale.getStatus()).isEqualTo("PROCESSING");
        assertThat(registry.find("orynx.memory.index.stale_finalizations_rejected.total").counter().count()).isEqualTo(1.0);

        // 4. Authorized replay succeeds; unauthorized fails closed.
        MemoryUserContext.set(7L, "jwt");
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-a", null, "jwt")).thenReturn(100L);
        when(outboxRepo.replayDeadLetter(eq(1L), eq(7L), eq(100L), anyLong())).thenReturn(1);
        assertThat(svc.replayDeadLetterForCurrentUser(1L, "org-a", null)).isTrue();
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 999L, "jwt"))
                .thenThrow(new UnauthorizedException("forbidden"));
        assertThatThrownBy(() -> svc.replayDeadLetterForCurrentUser(1L, null, 999L))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void dockerComposeWiresAiKernelSemanticEnvAndLocalAllowedOriginsDisabledByDefault() throws Exception {
        String yaml = Files.readString(Path.of("..", "..", "docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(yaml).contains("ORYNX_MEMORY_SERVICE_TIMEOUT_MS: ${ORYNX_MEMORY_SERVICE_TIMEOUT_MS:-2000}");
        assertThat(yaml).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED:-false}");
        assertThat(yaml).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_TOP_K: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_TOP_K:-5}");
        assertThat(yaml).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MAX_CONTEXT_CHARS: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MAX_CONTEXT_CHARS:-4000}");
        assertThat(yaml).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MIN_SCORE: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_MIN_SCORE:-0.25}");
        assertThat(yaml).contains("ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS: ${ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS:-http://local-embedding-service:8087}");
        assertThat(yaml).contains("ORYNX_MEMORY_SEMANTIC_ENABLED: ${ORYNX_MEMORY_SEMANTIC_ENABLED:-false}");
        assertThat(yaml).contains("ORYNX_EMBED_PROVIDER: ${ORYNX_EMBED_PROVIDER:-none}");
    }

    private static MemoryEntry entry(long id, long userId, Long orgRefId) {
        long now = System.currentTimeMillis();
        return MemoryEntry.builder()
                .id(id).userId(userId).orgRefId(orgRefId)
                .scope(MemoryScope.ORG).scopeKey("org-" + orgRefId).memoryKey("k." + id)
                .valueJson("{\"v\":" + id + "}").embeddingStatus("PENDING")
                .createdAt(now).updatedAt(now).build();
    }
}
