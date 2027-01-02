package com.orynx.memory.semantic;

import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.dto.UpsertMemoryRequest;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest;
import com.orynx.memory.service.MemoryService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Combined real-infrastructure E2E test:
 * Spring Boot memory-service -> PostgreSQL 17 (V1-V3) -> real JPA claimDueBatch ->
 * deterministic EmbeddingProvider -> real Qdrant v1.13.6 -> search & delete.
 *
 * <p>Disabled by default. Requires explicit authorization:
 * {@code .\mvnw.cmd test "-Dorynx.test.e2e.infra.enabled=true" "-Dtest=SemanticMemoryCombinedInfraE2ETest"}
 */
@EnabledIfSystemProperty(named = "orynx.test.e2e.infra.enabled", matches = "true")
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_memory",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.jwt.revocation.enabled=false",
        "orynx.internal.service-auth-token=test-internal-service-secret-32chars",
        "orynx.memory.semantic.enabled=true",
        "orynx.memory.semantic.indexer-enabled=false",
        "orynx.memory.semantic.qdrant-api-key=orynx-combined-it-key",
        "orynx.memory.semantic.collection-name=orynx_memories_e2e",
        "orynx.memory.semantic.vector-dimensions=4"
})
@Testcontainers(disabledWithoutDocker = true)
class SemanticMemoryCombinedInfraE2ETest {

    private static final String QDRANT_API_KEY = "orynx-combined-it-key";
    private static TimeZone previousTimeZone;

    @TempDir
    static Path qdrantStorage;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_mem_e2e_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @Container
    static final GenericContainer<?> QDRANT = new GenericContainer<>(DockerImageName.parse("qdrant/qdrant:v1.13.6"))
            .withExposedPorts(6333)
            .withEnv("QDRANT__SERVICE__API_KEY", QDRANT_API_KEY)
            .withEnv("QDRANT__TELEMETRY_DISABLED", "true")
            .withFileSystemBind(
                    System.getProperty("java.io.tmpdir") + "/orynx-qdrant-e2e-" + System.nanoTime(),
                    "/qdrant/storage", BindMode.READ_WRITE)
            .waitingFor(Wait.forHttp("/readyz")
                    .forPort(6333)
                    .withHeader("api-key", QDRANT_API_KEY)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofSeconds(30)));

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("orynx.memory.semantic.qdrant-url",
                () -> "http://" + QDRANT.getHost() + ":" + QDRANT.getMappedPort(6333));
    }

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private SemanticMemoryService semanticMemoryService;

    @Autowired
    private MemoryVectorOutboxRepository outboxRepository;

    @MockitoBean
    private EmbeddingProvider embeddingProvider;

    @MockitoBean
    private ScopeOwnershipVerifier ownershipVerifier;

    @AfterEach
    void cleanup() {
        MemoryUserContext.clear();
    }

    @Test
    void fullUpsertClaimEmbedQdrantSearchAndDeleteFlowOnRealPg17AndQdrant() {
        when(embeddingProvider.isAvailable()).thenReturn(true);
        when(embeddingProvider.providerName()).thenReturn("deterministic-e2e");
        when(embeddingProvider.modelName()).thenReturn("det-4d");
        when(embeddingProvider.dimensions()).thenReturn(4);
        when(embeddingProvider.embedPassage(anyString())).thenReturn(new float[]{1f, 0f, 0f, 0f});
        when(embeddingProvider.embedQuery(anyString())).thenReturn(new float[]{1f, 0f, 0f, 0f});
        when(ownershipVerifier.resolveAuthorizedOrgRefId(eq(7L), eq("org-10"), isNull(), any())).thenReturn(10L);
        when(ownershipVerifier.resolveAuthorizedOrgRefId(eq(7L), any(), eq(10L), any())).thenReturn(10L);
        when(ownershipVerifier.filterAuthorizedOrgRefIds(eq(7L), anySet(), any())).thenReturn(Set.of(10L));

        MemoryUserContext.set(7L, "e2e-jwt");
        UpsertMemoryRequest req = new UpsertMemoryRequest();
        req.setScope(MemoryScope.ORG);
        req.setScopeKey("org-10");
        req.setOrgKey("org-10");
        req.setMemoryKey("ops.rollback");
        req.setValue(Map.of("summary", "blue-green rollback guide"));
        req.setTags(List.of("ops"));

        long memId = memoryService.upsert(req).entry().getId();
        assertThat(outboxRepository.countByStatus("PENDING")).isEqualTo(1L);

        // Uses real PostgreSQL 17 native UPDATE ... RETURNING claimDueBatch + real Qdrant v1.13.6
        assertThat(semanticMemoryService.processPendingOutboxBatch()).isEqualTo(1);
        assertThat(outboxRepository.countByStatus("COMPLETED")).isEqualTo(1L);

        var search = semanticMemoryService.search(new SemanticSearchRequest(
                "rollback guide", 10L, null, null, null, null, null, 5, 0.5, false));
        assertThat(search.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                .containsExactly(memId);

        memoryService.delete(memId);
        assertThat(semanticMemoryService.processPendingOutboxBatch()).isEqualTo(1);
        var afterDelete = semanticMemoryService.search(new SemanticSearchRequest(
                "rollback guide", 10L, null, null, null, null, null, 5, 0.5, false));
        assertThat(afterDelete.results()).isEmpty();
    }
}
