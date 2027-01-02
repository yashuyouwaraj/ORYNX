package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MemoryVectorOutboxCrashRecoveryTest {

    @Test
    void expiredLeaseRecoveryAndStaleFinalizationRejectionProtectMemoryEntry() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(registry);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setVectorDimensions(3);
        props.setOutboxLeaseDurationMs(30_000L);
        props.setWorkerId("worker-alpha");
        props.setAllowedOrgRefIds(List.of("10"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.modelName()).thenReturn("embed-m");
        when(embedder.embed(anyString())).thenReturn(new float[]{1f, 0f, 0f});
        when(store.isConfigured()).thenReturn(true);

        com.orynx.memory.security.ScopeOwnershipVerifier verifier = mock(com.orynx.memory.security.ScopeOwnershipVerifier.class);
        when(verifier.resolveAuthorizedOrgRefId(1L, null, 10L, null)).thenReturn(10L);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        ReflectionTestUtils.setField(svc, "transactionManager", txMgr);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        long now = System.currentTimeMillis();
        MemoryVectorOutboxEntry staleClaim = MemoryVectorOutboxEntry.builder()
                .id(7L).eventId("ev-7").memoryId(70L).userId(1L).orgRefId(10L)
                .operation("UPSERT").status("PROCESSING").attempts(0).nextAttemptAt(now - 10)
                .claimedBy("worker-alpha").claimedAt(now).leaseExpiresAt(now + 30_000L)
                .claimGeneration(2L).createdAt(now).updatedAt(now).build();
        MemoryEntry entry = MemoryEntry.builder()
                .id(70L).userId(1L).orgRefId(10L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("k70").valueJson("{}").embeddingStatus("PENDING")
                .createdAt(now).updatedAt(now).build();

        when(outboxRepo.recoverExpiredLeases(anyLong())).thenReturn(2);
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), eq("worker-alpha"), anyLong()))
                .thenReturn(List.of(staleClaim));
        when(memRepo.findByIdAndUserId(70L, 1L)).thenReturn(Optional.of(entry));
        // Simulate another worker having reclaimed generation 3 -> stale generation 2 finalize returns 0
        when(outboxRepo.finalizeCompleted(eq(7L), eq(2L), anyLong())).thenReturn(0);

        int processed = svc.processPendingOutboxBatch();
        assertThat(processed).isZero();
        assertThat(entry.getEmbeddingStatus()).isEqualTo("PENDING");
        verify(memRepo, never()).save(any(MemoryEntry.class));
        assertThat(registry.find("orynx.memory.index.expired_leases_recovered.total").counter().count()).isEqualTo(2.0);
        assertThat(registry.find("orynx.memory.index.stale_finalizations_rejected.total").counter().count()).isEqualTo(1.0);
    }

    @Test
    void staleFailureFinalizationIsRejectedWithoutIncrementingRetryMetric() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        when(txMgr.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(registry);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setVectorDimensions(3);
        props.setWorkerId("worker-beta");
        props.setAllowedOrgRefIds(List.of("10"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.embedPassage(anyString())).thenThrow(
                new EmbeddingException(EmbeddingException.ErrorCategory.TIMEOUT, true, "timeout"));
        when(store.isConfigured()).thenReturn(true);

        com.orynx.memory.security.ScopeOwnershipVerifier verifier = mock(com.orynx.memory.security.ScopeOwnershipVerifier.class);
        when(verifier.resolveAuthorizedOrgRefId(1L, null, 10L, null)).thenReturn(10L);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        ReflectionTestUtils.setField(svc, "transactionManager", txMgr);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        long now = System.currentTimeMillis();
        MemoryVectorOutboxEntry claim = MemoryVectorOutboxEntry.builder()
                .id(8L).eventId("ev-8").memoryId(80L).userId(1L).orgRefId(10L).operation("UPSERT")
                .status("PROCESSING").attempts(0).nextAttemptAt(now - 10)
                .claimGeneration(1L).createdAt(now).updatedAt(now).build();
        when(outboxRepo.recoverExpiredLeases(anyLong())).thenReturn(0);
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), eq("worker-beta"), anyLong()))
                .thenReturn(List.of(claim));
        when(memRepo.findByIdAndUserId(80L, 1L)).thenReturn(Optional.of(MemoryEntry.builder()
                .id(80L).userId(1L).orgRefId(10L).scope(MemoryScope.ORG).scopeKey("default")
                .memoryKey("k80").valueJson("{}").createdAt(now).updatedAt(now).build()));
        when(outboxRepo.finalizeFailed(eq(8L), eq(1L), anyLong(), anyString(), anyLong())).thenReturn(0);

        assertThat(svc.processPendingOutboxBatch()).isZero();
        assertThat(registry.find("orynx.memory.index.stale_finalizations_rejected.total").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("orynx.memory.index.retries.total").counter()).isNull();
    }

    @Test
    void statusReportsProcessingCountAndLeaseValidationRejectsShortLease() {
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        SemanticMemoryProperties props = new SemanticMemoryProperties();
        when(embedder.isAvailable()).thenReturn(false);
        when(embedder.providerName()).thenReturn("none");
        when(embedder.modelName()).thenReturn("");
        when(store.healthCheck()).thenReturn(false);
        when(outboxRepo.countByStatus("PENDING")).thenReturn(3L);
        when(outboxRepo.countByStatus("PROCESSING")).thenReturn(2L);
        when(outboxRepo.countByStatus("FAILED")).thenReturn(1L);
        when(outboxRepo.countByStatus("COMPLETED")).thenReturn(9L);

        SemanticMemoryService svc = new SemanticMemoryService(
                mock(MemoryEntryRepository.class), outboxRepo, embedder, store, props, null);
        var status = svc.getStatus();
        assertThat(status.outboxPending()).isEqualTo(3L);
        assertThat(status.outboxProcessing()).isEqualTo(2L);
        assertThat(status.outboxFailed()).isEqualTo(1L);
        assertThat(status.outboxCompleted()).isEqualTo(9L);

        SemanticMemoryProperties badLease = new SemanticMemoryProperties();
        badLease.setEnabled(true);
        badLease.setQdrantApiKey("test-qdrant-key");
        badLease.setOutboxLeaseDurationMs(500L);
        assertThatThrownBy(badLease::validateConfiguration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(">= 1000");
    }

    @Test
    void schedulerIsDisabledByDefaultActivatesWhenEnabledAndGuardsOverlaps() throws Exception {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(SemanticMemoryService.class, () -> mock(SemanticMemoryService.class))
                .withUserConfiguration(MemoryVectorOutboxScheduler.class);

        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(MemoryVectorOutboxScheduler.class));
        runner.withPropertyValues("orynx.memory.semantic.indexer-enabled=true")
                .run(ctx -> assertThat(ctx).hasSingleBean(MemoryVectorOutboxScheduler.class));

        SemanticMemoryService slowSvc = mock(SemanticMemoryService.class);
        when(slowSvc.isIndexerEnabled()).thenReturn(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        when(slowSvc.processPendingOutboxBatch()).thenAnswer(inv -> {
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return 1;
        });

        MemoryVectorOutboxScheduler scheduler = new MemoryVectorOutboxScheduler(slowSvc);
        ExecutorService exec = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = exec.submit(scheduler::drainOutbox);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.drainOutbox(); // overlapping invocation must be skipped and recorded
            verify(slowSvc, times(1)).recordClaimConflict();
            release.countDown();
            f1.get(5, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void claimDueBatchDoesNotCarryModifyingAnnotationForReturningQuery() throws Exception {
        var method = MemoryVectorOutboxRepository.class.getMethod(
                "claimDueBatch", int.class, long.class, int.class, String.class, long.class);
        assertThat(method.isAnnotationPresent(org.springframework.data.jpa.repository.Modifying.class)).isFalse();
    }
}
