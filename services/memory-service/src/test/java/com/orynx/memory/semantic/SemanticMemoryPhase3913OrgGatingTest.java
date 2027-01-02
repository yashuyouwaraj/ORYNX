package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import com.orynx.memory.semantic.SemanticMemoryOrganizationAccessPolicy.DenialReason;
import com.orynx.memory.semantic.SemanticMemoryOrganizationAccessPolicy.Operation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase3913OrgGatingTest {

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
    }

    @Test
    void allowlistConfigurationIsEmptyByDefaultStrictAndImmutableAfterStartup() {
        SemanticMemoryProperties defaults = new SemanticMemoryProperties();
        assertThat(defaults.getAllowedOrgRefIds()).isEmpty();
        assertThat(defaults.getAllowedOrgRefIdSet()).isEmpty();
        defaults.validateConfiguration();
        assertThatThrownBy(() -> defaults.setAllowedOrgRefIds(List.of("100")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("immutable");

        // Multiple valid org IDs + defensive copy against external mutation.
        SemanticMemoryProperties multi = new SemanticMemoryProperties();
        List<String> mutable = new ArrayList<>(List.of("100", "200"));
        multi.setAllowedOrgRefIds(mutable);
        mutable.add("300");
        assertThat(multi.getAllowedOrgRefIdSet()).containsExactlyInAnyOrder(100L, 200L);
        assertThatThrownBy(() -> multi.getAllowedOrgRefIds().add("400"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> multi.getAllowedOrgRefIdSet().add(400L))
                .isInstanceOf(UnsupportedOperationException.class);

        // Reject blank, null, malformed, leading zero, negative, zero, wildcard, and non-org identifiers.
        List<List<String>> invalidInputs = List.of(
                List.of(""),
                List.of("   "),
                List.of("*"),
                List.of("all"),
                List.of("0"),
                List.of("-1"),
                List.of("0100"),
                List.of("org-100"),
                List.of("wf-1"),
                List.of("100,200")
        );
        for (List<String> bad : invalidInputs) {
            SemanticMemoryProperties p = new SemanticMemoryProperties();
            assertThatThrownBy(() -> p.setAllowedOrgRefIds(bad))
                    .isInstanceOf(IllegalStateException.class);
        }
        List<String> withNull = new ArrayList<>();
        withNull.add(null);
        SemanticMemoryProperties nullEntry = new SemanticMemoryProperties();
        assertThatThrownBy(() -> nullEntry.setAllowedOrgRefIds(withNull))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void accessPolicyFailsClosedForEveryMissingUnauthorizedOrUnlistedCondition() {
        SemanticMemoryProperties props = new SemanticMemoryProperties();
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);
        SemanticMemoryOrganizationAccessPolicy policy = new SemanticMemoryOrganizationAccessPolicy(props, verifier);

        // Master disabled -> deny
        assertThat(policy.evaluate(Operation.SEARCH, 7L, "org-a", 100L, "jwt").reason())
                .isEqualTo(DenialReason.FEATURE_DISABLED);

        // Enable master only; indexer still disabled -> INDEX_SCHEDULED denied
        props.setEnabled(true);
        props.setAllowedOrgRefIds(List.of("100"));
        assertThat(policy.evaluate(Operation.INDEX_SCHEDULED, 7L, "org-a", 100L, "jwt").reason())
                .isEqualTo(DenialReason.OPERATION_DISABLED);

        // Missing user -> deny
        assertThat(policy.evaluate(Operation.SEARCH, null, "org-a", 100L, "jwt").reason())
                .isEqualTo(DenialReason.MISSING_USER);

        // Verifier unavailable -> deny
        assertThat(policy.evaluate(Operation.SEARCH, 7L, "org-a", 100L, "jwt", null).reason())
                .isEqualTo(DenialReason.VERIFIER_UNAVAILABLE);

        // Missing/ambiguous org -> deny
        when(verifier.resolveAuthorizedOrgRefId(7L, null, null, "jwt")).thenReturn(null);
        assertThat(policy.evaluate(Operation.SEARCH, 7L, null, null, "jwt").reason())
                .isEqualTo(DenialReason.ORG_MISSING_OR_AMBIGUOUS);

        // Suspended/revoked/forged org -> deny
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-susp", null, "jwt"))
                .thenThrow(new UnauthorizedException("suspended"));
        assertThat(policy.evaluate(Operation.SEARCH, 7L, "org-susp", null, "jwt").reason())
                .isEqualTo(DenialReason.ORG_UNAUTHORIZED_OR_INACTIVE);

        // Valid active org NOT in allowlist -> deny
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-b", 200L, "jwt")).thenReturn(200L);
        assertThat(policy.evaluate(Operation.SEARCH, 7L, "org-b", 200L, "jwt").reason())
                .isEqualTo(DenialReason.ORG_NOT_ALLOWLISTED);

        // Valid active org IN allowlist -> allow
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-a", 100L, "jwt")).thenReturn(100L);
        var ok = policy.evaluate(Operation.SEARCH, 7L, "org-a", 100L, "jwt");
        assertThat(ok.allowed()).isTrue();
        assertThat(ok.authorizedOrgRefId()).isEqualTo(100L);

        // DELETE always permitted for stale vector cleanup
        assertThat(policy.evaluate(Operation.INDEX_DELETE, 7L, null, 200L, null).allowed()).isTrue();
    }

    @Test
    void indexingEnforcesAllowlistAtEnqueueWorkerReplayAndPreservesDeleteAfterRemoval() {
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
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.modelName()).thenReturn("intfloat/multilingual-e5-small");
        when(embedder.embedPassage(anyString())).thenReturn(new float[]{1f, 0f, 0f});
        when(store.isConfigured()).thenReturn(true);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, metrics);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);
        ReflectionTestUtils.setField(svc, "transactionManager", txMgr);

        // 1. Enqueue UPSERT allowed for org 100, suppressed for unlisted org 200 and null org
        svc.enqueueIndexOperation(entry(1L, 7L, 100L, "PENDING"), "UPSERT");
        svc.enqueueIndexOperation(entry(2L, 7L, 200L, "PENDING"), "UPSERT");
        svc.enqueueIndexOperation(entry(3L, 7L, null, "PENDING"), "UPSERT");
        verify(outboxRepo, times(1)).save(argThat(o -> o.getMemoryId() == 1L && "UPSERT".equals(o.getOperation())));

        // 2. Worker denies pending UPSERT for unlisted org 200 -> DEAD_LETTER (NON_RETRYABLE), zero embedder/Qdrant calls
        long now = System.currentTimeMillis();
        MemoryVectorOutboxEntry unlistedUpsert = MemoryVectorOutboxEntry.builder()
                .id(10L).eventId("ev-10").memoryId(2L).userId(7L).orgRefId(200L).operation("UPSERT")
                .status("PROCESSING").attempts(0).nextAttemptAt(now - 10).claimGeneration(1L)
                .createdAt(now).updatedAt(now).build();
        when(outboxRepo.recoverExpiredLeases(anyLong())).thenReturn(0);
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong()))
                .thenReturn(List.of(unlistedUpsert));
        when(outboxRepo.finalizeDeadLetter(eq(10L), eq(1L), eq("NON_RETRYABLE"), anyString(), anyLong())).thenReturn(1);
        when(memRepo.findByIdAndUserId(2L, 7L)).thenReturn(Optional.of(entry(2L, 7L, 200L, "PENDING")));

        assertThat(svc.processPendingOutboxBatch()).isZero();
        assertThat(unlistedUpsert.getStatus()).isEqualTo("DEAD_LETTER");
        assertThat(unlistedUpsert.getFailureClassification()).isEqualTo("NON_RETRYABLE");
        verify(embedder, never()).embedPassage(anyString());
        verify(store, never()).upsertPoint(any());
        assertThat(registry.counter("orynx.memory.semantic.auth_denials.total", "operation", "index").count())
                .isEqualTo(1.0);

        // 3. Previously indexed DELETE for unlisted org 200 is ALWAYS enqueued and processed
        MemoryEntry removedOrgIndexed = entry(4L, 7L, 200L, "INDEXED");
        removedOrgIndexed.setIndexedAt(now - 1000L);
        svc.enqueueIndexOperation(removedOrgIndexed, "DELETE");
        verify(outboxRepo).save(argThat(o -> o.getMemoryId() == 4L && "DELETE".equals(o.getOperation())));

        MemoryVectorOutboxEntry deleteItem = MemoryVectorOutboxEntry.builder()
                .id(11L).eventId("ev-11").memoryId(4L).userId(7L).orgRefId(200L).operation("DELETE")
                .status("PROCESSING").attempts(0).nextAttemptAt(now - 10).claimGeneration(1L)
                .createdAt(now).updatedAt(now).build();
        when(outboxRepo.claimDueBatch(anyInt(), anyLong(), anyInt(), anyString(), anyLong()))
                .thenReturn(List.of(deleteItem));
        when(outboxRepo.finalizeCompleted(eq(11L), eq(1L), anyLong())).thenReturn(1);
        assertThat(svc.processPendingOutboxBatch()).isEqualTo(1);
        verify(store).deletePoint(QdrantVectorStore.stablePointId(4L));

        // 4. Dead-letter replay for unlisted org 200 rejected before repository call
        MemoryUserContext.set(7L, "jwt");
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-b", 200L, "jwt")).thenReturn(200L);
        assertThatThrownBy(() -> svc.replayDeadLetterForCurrentUser(10L, "org-b", 200L))
                .isInstanceOf(UnauthorizedException.class);
        verify(outboxRepo, never()).replayDeadLetter(anyLong(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void retrievalBlocksUnlistedOrgBeforeQdrantAndReportsScopedStatusEnabledFlag() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("local");
        when(embedder.modelName()).thenReturn("intfloat/multilingual-e5-small");
        when(embedder.dimensions()).thenReturn(384);
        when(embedder.embedQuery(anyString())).thenReturn(new float[]{1f, 0f, 0f});
        when(store.isConfigured()).thenReturn(true);
        when(store.healthCheck()).thenReturn(true);

        SemanticMemoryService svc = new SemanticMemoryService(memRepo, outboxRepo, embedder, store, props, null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        when(verifier.resolveAuthorizedOrgRefId(7L, null, 200L, "jwt")).thenReturn(200L);
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 100L, "jwt")).thenReturn(100L);
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-b", null, "jwt")).thenReturn(200L);
        when(verifier.resolveAuthorizedOrgRefId(7L, "org-a", null, "jwt")).thenReturn(100L);

        MemoryUserContext.set(7L, "jwt");
        // Unlisted org 200 denied BEFORE embedder/Qdrant access.
        assertThatThrownBy(() -> svc.search(new SemanticSearchRequest(
                "rollback", 200L, null, null, null, null, null, 5, 0.2, false)))
                .isInstanceOf(UnauthorizedException.class);
        verify(embedder, never()).embedQuery(anyString());
        verify(store, never()).search(any(), any(), anyInt(), anyDouble());

        // Scoped status reports false for unlisted org 200, true for allowlisted org 100.
        assertThat(svc.getStatusForCurrentUser("org-b", null).semanticEnabled()).isFalse();
        assertThat(svc.getStatusForCurrentUser("org-a", null).semanticEnabled()).isTrue();

        // Forged Qdrant hit belonging to org 200 dropped by PG post-verification even on org 100 search.
        when(store.search(any(), any(), anyInt(), anyDouble())).thenReturn(List.of(
                new VectorStore.VectorSearchHit("p-forged", 99L, 0.99, Map.of("orgRefId", 100L))
        ));
        when(memRepo.findByIdAndUserId(99L, 7L)).thenReturn(Optional.of(entry(99L, 7L, 200L, "INDEXED")));
        var resp = svc.search(new SemanticSearchRequest(
                "rollback", 100L, null, null, null, null, null, 5, 0.2, false));
        assertThat(resp.results()).isEmpty();
    }

    @Test
    void composeAndPropertiesKeepEmptyAllowlistsAndDisabledDefaults() throws Exception {
        String compose = Files.readString(Path.of("..", "..", "docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(compose).contains("ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS: ${ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS:-}");
        assertThat(compose).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ALLOWED_ORG_REF_IDS:-}");

        String memProps = Files.readString(Path.of("src", "main", "resources", "application.properties"), StandardCharsets.UTF_8);
        assertThat(memProps).contains("orynx.memory.semantic.allowed-org-ref-ids=${ORYNX_MEMORY_SEMANTIC_ALLOWED_ORG_REF_IDS:}");
    }

    private static MemoryEntry entry(long id, long userId, Long orgRefId, String status) {
        long now = System.currentTimeMillis();
        return MemoryEntry.builder()
                .id(id).userId(userId).orgRefId(orgRefId)
                .scope(MemoryScope.ORG).scopeKey(orgRefId != null ? "org-" + orgRefId : "default")
                .memoryKey("k." + id).valueJson("{\"v\":" + id + "}")
                .embeddingModel("intfloat/multilingual-e5-small")
                .embeddingStatus(status).createdAt(now).updatedAt(now).build();
    }
}
