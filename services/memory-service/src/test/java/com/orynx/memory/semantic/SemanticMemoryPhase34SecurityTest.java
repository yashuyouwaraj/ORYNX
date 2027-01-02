package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase34SecurityTest {

    @AfterEach
    void clearContext() {
        MemoryUserContext.clear();
    }

    @Test
    void nullOrgSearchBatchFiltersSuspendedRevokedCrossOrgAndPreservesLegacyAndActive() {
        MemoryEntryRepository memoryRepo = mock(MemoryEntryRepository.class);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore vectorStore = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        SemanticMemoryService svc = new SemanticMemoryService(
                memoryRepo, outboxRepo, embedder, vectorStore, enabledProps(), null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("stub");
        when(embedder.modelName()).thenReturn("stub-model");
        when(embedder.embed(anyString())).thenReturn(new float[]{1f, 0f});
        when(vectorStore.isConfigured()).thenReturn(true);
        when(vectorStore.search(any(), any(), anyInt(), anyDouble())).thenReturn(List.of(
                new VectorStore.VectorSearchHit("p1", 1L, 0.95, Map.of()), // active org 100
                new VectorStore.VectorSearchHit("p2", 2L, 0.90, Map.of()), // suspended org 200
                new VectorStore.VectorSearchHit("p3", 3L, 0.85, Map.of()), // revoked org 300
                new VectorStore.VectorSearchHit("p4", 4L, 0.80, Map.of()), // legacy null org
                new VectorStore.VectorSearchHit("p5", 5L, 0.75, Map.of()), // deleted (missing in PG)
                new VectorStore.VectorSearchHit("p6", 6L, 0.70, Map.of())  // expired
        ));

        long now = System.currentTimeMillis();
        when(memoryRepo.findByIdAndUserId(1L, 7L)).thenReturn(Optional.of(entry(1L, 7L, 100L, now + 60_000)));
        when(memoryRepo.findByIdAndUserId(2L, 7L)).thenReturn(Optional.of(entry(2L, 7L, 200L, now + 60_000)));
        when(memoryRepo.findByIdAndUserId(3L, 7L)).thenReturn(Optional.of(entry(3L, 7L, 300L, now + 60_000)));
        when(memoryRepo.findByIdAndUserId(4L, 7L)).thenReturn(Optional.of(entry(4L, 7L, null, now + 60_000)));
        when(memoryRepo.findByIdAndUserId(5L, 7L)).thenReturn(Optional.empty());
        when(memoryRepo.findByIdAndUserId(6L, 7L)).thenReturn(Optional.of(entry(6L, 7L, 100L, now - 1_000)));

        // Only org 100 is authorized and active.
        when(verifier.filterAuthorizedOrgRefIds(eq(7L), eq(Set.of(100L, 200L, 300L)), eq("tok")))
                .thenReturn(Set.of(100L));

        MemoryUserContext.set(7L, "tok");
        SemanticSearchResponse resp = svc.search(new SemanticSearchRequest(
                "rollback policy", null, null, null, null, null, null, 10, 0.1, false));

        assertThat(resp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(1L, 4L);
        verify(verifier, times(1)).filterAuthorizedOrgRefIds(eq(7L), eq(Set.of(100L, 200L, 300L)), eq("tok"));
    }

    @Test
    void nullOrgSearchFailsClosedWhenVerifierUnavailableAndDropsOrgScopedEntries() {
        MemoryEntryRepository memoryRepo = mock(MemoryEntryRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore vectorStore = mock(VectorStore.class);

        SemanticMemoryService svc = new SemanticMemoryService(
                memoryRepo, mock(MemoryVectorOutboxRepository.class), embedder, vectorStore, enabledProps(), null);

        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("stub");
        when(embedder.modelName()).thenReturn("stub-model");
        when(embedder.embed(anyString())).thenReturn(new float[]{1f, 0f});
        when(vectorStore.isConfigured()).thenReturn(true);
        when(vectorStore.search(any(), any(), anyInt(), anyDouble())).thenReturn(List.of(
                new VectorStore.VectorSearchHit("p1", 1L, 0.9, Map.of()),
                new VectorStore.VectorSearchHit("p2", 2L, 0.8, Map.of())
        ));
        when(memoryRepo.findByIdAndUserId(1L, 7L)).thenReturn(Optional.of(entry(1L, 7L, 100L, null)));
        when(memoryRepo.findByIdAndUserId(2L, 7L)).thenReturn(Optional.of(entry(2L, 7L, null, null)));

        MemoryUserContext.set(7L, "tok");
        SemanticSearchResponse resp = svc.search(new SemanticSearchRequest(
                "policy", null, null, null, null, null, null, 10, 0.1, false));
        assertThat(resp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(2L);

        // Explicit orgRefId without verifier must fail closed.
        assertThatThrownBy(() -> svc.search(new SemanticSearchRequest(
                "policy", 100L, null, null, null, null, null, 10, 0.1, false)))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void explicitOrgRefIdRejectsSpoofedOrRevokedOrganization() {
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);
        when(verifier.resolveAuthorizedOrgRefId(eq(7L), isNull(), eq(999L), eq("tok")))
                .thenThrow(new UnauthorizedException("revoked"));

        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        when(embedder.isAvailable()).thenReturn(true);
        when(store.isConfigured()).thenReturn(true);
        SemanticMemoryService activeSvc = new SemanticMemoryService(
                mock(MemoryEntryRepository.class), mock(MemoryVectorOutboxRepository.class),
                embedder, store, enabledProps(), null);
        ReflectionTestUtils.setField(activeSvc, "ownershipVerifier", verifier);

        MemoryUserContext.set(7L, "tok");
        assertThatThrownBy(() -> activeSvc.search(new SemanticSearchRequest(
                "secret", 999L, null, null, null, null, null, 10, 0.1, false)))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void qdrantApiKeyIsRequiredWhenEnabledAndUnrestrictedWhenDisabled() {
        SemanticMemoryProperties disabled = new SemanticMemoryProperties();
        disabled.setEnabled(false);
        disabled.setQdrantApiKey("");
        disabled.validateConfiguration();

        for (String bad : new String[]{null, "", "   "}) {
            SemanticMemoryProperties p = new SemanticMemoryProperties();
            p.setEnabled(true);
            p.setQdrantApiKey(bad);
            assertThatThrownBy(p::validateConfiguration)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("QDRANT_API_KEY");
        }
    }

    private static SemanticMemoryProperties enabledProps() {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantApiKey("unit-test-key");
        return p;
    }

    private static MemoryEntry entry(long id, long userId, Long orgRefId, Long expiresAt) {
        MemoryEntry e = new MemoryEntry();
        e.setId(id);
        e.setUserId(userId);
        e.setOrgRefId(orgRefId);
        e.setScope(MemoryScope.ORG);
        e.setScopeKey(orgRefId != null ? "org-" + orgRefId : "default");
        e.setMemoryKey("key." + id);
        e.setValueJson("{\"note\":\"value-" + id + "\"}");
        e.setTagsJson("[]");
        e.setExpiresAt(expiresAt);
        e.setUpdatedAt(System.currentTimeMillis());
        return e;
    }
}
