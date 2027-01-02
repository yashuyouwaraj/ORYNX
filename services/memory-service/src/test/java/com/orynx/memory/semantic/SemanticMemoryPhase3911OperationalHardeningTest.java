package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.metrics.MemoryMetrics;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase3911OperationalHardeningTest {

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
    }

    @Test
    void payloadIncludesEmbeddingModelAndAuthoritativeMissionIdWithoutLeakingValue() {
        MemoryEntry withMission = entry(1L, 7L, 100L, "[\"ops\",\"mission.m-42\"]", "intfloat/multilingual-e5-small");
        Map<String, Object> payload = SemanticMemoryService.buildNonSecretPayload(
                withMission, "sha256hex", "intfloat/multilingual-e5-small");

        assertThat(payload)
                .containsEntry("embeddingModel", "intfloat/multilingual-e5-small")
                .containsEntry("missionId", "m-42")
                .containsEntry("userId", 7L)
                .containsEntry("orgRefId", 100L)
                .containsEntry("scope", "ORG")
                .doesNotContainKey("valueJson")
                .doesNotContainKey("value");
        assertThat(payload.values().toString()).doesNotContain("secret-note");

        MemoryEntry withoutMission = entry(2L, 7L, 100L, "[\"ops\"]", "intfloat/multilingual-e5-small");
        Map<String, Object> noMissionPayload = SemanticMemoryService.buildNonSecretPayload(
                withoutMission, "sha256hex", "intfloat/multilingual-e5-small");
        assertThat(noMissionPayload).doesNotContainKey("missionId");
        assertThat(noMissionPayload).containsEntry("embeddingModel", "intfloat/multilingual-e5-small");
    }

    @Test
    void searchRejectsMismatchedEmbeddingModelAndForgedMissionId() {
        MemoryEntryRepository memRepo = mock(MemoryEntryRepository.class);
        EmbeddingProvider embedder = mock(EmbeddingProvider.class);
        VectorStore store = mock(VectorStore.class);
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(true);
        props.setAllowedOrgRefIds(List.of("100"));
        when(embedder.isAvailable()).thenReturn(true);
        when(embedder.providerName()).thenReturn("local");
        when(embedder.modelName()).thenReturn("intfloat/multilingual-e5-small");
        when(embedder.embedQuery(anyString())).thenReturn(new float[]{1f, 0f, 0f});
        when(store.isConfigured()).thenReturn(true);
        when(verifier.resolveAuthorizedOrgRefId(7L, null, 100L, "jwt")).thenReturn(100L);

        SemanticMemoryService svc = new SemanticMemoryService(
                memRepo, mock(MemoryVectorOutboxRepository.class), embedder, store, props, null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        // Hit 1: valid model & matching authoritative mission.m-42
        MemoryEntry valid = entry(10L, 7L, 100L, "[\"mission.m-42\"]", "intfloat/multilingual-e5-small");
        // Hit 2: incompatible PG model
        MemoryEntry wrongPgModel = entry(11L, 7L, 100L, "[\"mission.m-42\"]", "other/model-v2");
        // Hit 3: forged Qdrant missionId (PG says m-99)
        MemoryEntry forgedMission = entry(12L, 7L, 100L, "[\"mission.m-99\"]", "intfloat/multilingual-e5-small");
        // Hit 4: incompatible Qdrant payload model
        MemoryEntry wrongPayloadModel = entry(13L, 7L, 100L, "[\"mission.m-42\"]", null);

        when(memRepo.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(valid));
        when(memRepo.findByIdAndUserId(11L, 7L)).thenReturn(Optional.of(wrongPgModel));
        when(memRepo.findByIdAndUserId(12L, 7L)).thenReturn(Optional.of(forgedMission));
        when(memRepo.findByIdAndUserId(13L, 7L)).thenReturn(Optional.of(wrongPayloadModel));
        when(store.search(any(), any(), anyInt(), anyDouble())).thenReturn(List.of(
                new VectorStore.VectorSearchHit("p10", 10L, 0.9, Map.of("embeddingModel", "intfloat/multilingual-e5-small", "missionId", "m-42")),
                new VectorStore.VectorSearchHit("p11", 11L, 0.95, Map.of("missionId", "m-42")),
                new VectorStore.VectorSearchHit("p12", 12L, 0.99, Map.of("embeddingModel", "intfloat/multilingual-e5-small", "missionId", "m-42")),
                new VectorStore.VectorSearchHit("p13", 13L, 0.92, Map.of("embeddingModel", "legacy/model-v0", "missionId", "m-42"))
        ));

        MemoryUserContext.set(7L, "jwt");
        var resp = svc.search(new SemanticSearchRequest(
                "query", 100L, MemoryScope.ORG, null, "m-42", null, null, 10, 0.1, false));
        assertThat(resp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(10L);
    }

    @Test
    void prometheusConfigsAndAlertsMatchBoundedRealMetrics() throws Exception {
        String prom = Files.readString(Path.of("..", "..", "monitoring", "prometheus", "prometheus.yml"), StandardCharsets.UTF_8);
        String promMulti = Files.readString(Path.of("..", "..", "monitoring", "prometheus", "prometheus.multi-execution.yml"), StandardCharsets.UTF_8);
        String alerts = Files.readString(Path.of("..", "..", "monitoring", "prometheus", "rules", "alert-rules.yml"), StandardCharsets.UTF_8);

        for (String cfg : List.of(prom, promMulti)) {
            assertThat(cfg).contains("memory-service:9100");
            assertThat(cfg).contains("local-embedding-service:8087");
            assertThat(cfg).doesNotContain("api-key").doesNotContain("X-Service-Auth");
        }
        assertThat(alerts).contains("orynx_semantic_memory_alerts");
        assertThat(alerts).contains("orynx_memory_embedding_errors_total");
        assertThat(alerts).contains("orynx_local_embed_model_ready");
        assertThat(alerts).contains("orynx_memory_qdrant_errors_total");
        assertThat(alerts).contains("orynx_memory_index_outbox_pending");
        assertThat(alerts).contains("orynx_memory_index_outbox_oldest_pending_age_seconds");
        assertThat(alerts).contains("orynx_memory_index_outbox_dead_letter");
        assertThat(alerts).contains("orynx_memory_semantic_search_errors_total");
        assertThat(alerts).contains("orynx_memory_semantic_auth_denials_total");

        // Verify all new Micrometer meters carry zero high-cardinality tags.
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        MemoryMetrics m = new MemoryMetrics(reg);
        m.recordQdrantError("search", "auth");
        m.recordSemanticSearch(1_000_000L, "unavailable");
        m.recordSemanticAuthDenial("search");
        m.updateOutboxBacklog(5L, 1L, 120L);
        for (Meter meter : reg.getMeters()) {
            assertThat(meter.getId().getTags()).extracting(t -> t.getKey())
                    .doesNotContain("userId", "orgRefId", "memoryKey", "query", "tenantId", "missionId");
        }
    }

    @Test
    void defaultsAndComposeRemainDisabledWithoutHardcodedUserPathAndFailClosed() throws Exception {
        SemanticMemoryProperties defaults = new SemanticMemoryProperties();
        assertThat(defaults.isEnabled()).isFalse();
        assertThat(defaults.isIndexerEnabled()).isFalse();
        assertThat(defaults.getEmbeddingProvider()).isEqualTo("none");

        String compose = Files.readString(Path.of("..", "..", "docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(compose).contains("ORYNX_MEMORY_SEMANTIC_ENABLED: ${ORYNX_MEMORY_SEMANTIC_ENABLED:-false}");
        assertThat(compose).contains("ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED: ${ORYNX_MEMORY_SEMANTIC_INDEXER_ENABLED:-false}");
        assertThat(compose).contains("ORYNX_EMBED_PROVIDER: ${ORYNX_EMBED_PROVIDER:-none}");
        assertThat(compose).contains("ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED: ${ORYNX_AI_KERNEL_SEMANTIC_MEMORY_ENABLED:-false}");
        assertThat(compose).contains("${ORYNX_LOCAL_EMBED_MODEL_DIR:-~/.orynx-model-cache/multilingual-e5-small}:/models/multilingual-e5-small:ro");
        assertThat(compose).doesNotContain("C:\\Users\\");
        assertThat(compose).contains("orynx-monitoring");

        // Unauthorized org cannot call search/status/reindex while disabled or enabled.
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);
        when(verifier.resolveAuthorizedOrgRefId(7L, "other-org", 999L, "jwt"))
                .thenThrow(new UnauthorizedException("forbidden"));
        SemanticMemoryService svc = new SemanticMemoryService(
                mock(MemoryEntryRepository.class), mock(MemoryVectorOutboxRepository.class),
                mock(EmbeddingProvider.class), mock(VectorStore.class), defaults, null);
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        MemoryUserContext.set(7L, "jwt");
        assertThatThrownBy(() -> svc.reindexCurrentUser("other-org", 999L))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.getStatusForCurrentUser("other-org", 999L))
                .isInstanceOf(UnauthorizedException.class);
    }

    private static MemoryEntry entry(long id, long userId, long orgRefId, String tagsJson, String model) {
        long now = System.currentTimeMillis();
        return MemoryEntry.builder()
                .id(id).userId(userId).orgRefId(orgRefId)
                .scope(MemoryScope.ORG).scopeKey("org-" + orgRefId).memoryKey("k." + id)
                .valueJson("{\"note\":\"secret-note\"}").tagsJson(tagsJson)
                .embeddingModel(model).embeddingStatus("INDEXED")
                .createdAt(now).updatedAt(now).build();
    }
}
