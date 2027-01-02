package com.orynx.memory.semantic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated real-server Qdrant v1.13.6 integration and restart-persistence test suite.
 *
 * <p>Disabled by default so routine builds never start Qdrant containers unexpectedly.
 * Run explicitly only after authorization:
 * {@code .\mvnw.cmd test -Dorynx.test.qdrant.enabled=true "-Dtest=QdrantVectorStoreIntegrationTest"}
 *
 * <p>Uses an isolated {@code @TempDir} bind-mount — never touches the ORYNX {@code orynx_qdrant_data} volume.
 */
@EnabledIfSystemProperty(named = "orynx.test.qdrant.enabled", matches = "true")
@Testcontainers(disabledWithoutDocker = true)
class QdrantVectorStoreIntegrationTest {

    private static final String QDRANT_IMAGE = "qdrant/qdrant:v1.13.6";
    private static final String TEST_API_KEY = "orynx-qdrant-it-key";
    private static final String COLLECTION = "orynx_memories_it";

    @Test
    void collectionLifecycleVectorCrudFilteringAuthAndRestartPersistence(@TempDir Path storageDir) {
        try (GenericContainer<?> qdrant1 = newQdrant(storageDir)) {
            qdrant1.start();
            String url = "http://" + qdrant1.getHost() + ":" + qdrant1.getMappedPort(6333);

            QdrantVectorStore store = new QdrantVectorStore(props(url, TEST_API_KEY));
            assertThat(store.healthCheck()).isTrue();

            // 1. Collection lifecycle & idempotency
            store.ensureCollection(4, "Cosine");
            store.ensureCollection(4, "Cosine");

            assertThatThrownBy(() -> store.ensureCollection(8, "Cosine"))
                    .isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("dimension mismatch");
            assertThatThrownBy(() -> store.ensureCollection(4, "Dot"))
                    .isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("distance mismatch");

            // 2. Auth checks (missing & invalid keys must fail closed without destructive recreate)
            QdrantVectorStore noKeyStore = new QdrantVectorStore(props(url, ""));
            assertThatThrownBy(() -> noKeyStore.ensureCollection(4, "Cosine"))
                    .isInstanceOf(IllegalStateException.class);
            QdrantVectorStore badKeyStore = new QdrantVectorStore(props(url, "wrong-key"));
            assertThatThrownBy(() -> badKeyStore.ensureCollection(4, "Cosine"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("HTTP 401");

            // 3. Vector lifecycle & all 7 payload filters
            long now = System.currentTimeMillis();
            String p1 = QdrantVectorStore.stablePointId(1001L);
            String p2 = QdrantVectorStore.stablePointId(1002L);
            String pExpired = QdrantVectorStore.stablePointId(1003L);

            store.upsertPoint(new VectorStore.VectorPoint(p1, 1001L, new float[]{1f, 0f, 0f, 0f}, Map.of(
                    "memoryId", 1001L, "userId", 7L, "orgRefId", 10L, "scope", "ORG",
                    "scopeKey", "acme", "missionId", "m-1", "tags", List.of("ops"), "expiresAt", 0L)));
            store.upsertPoint(new VectorStore.VectorPoint(p2, 1002L, new float[]{0.9f, 0.1f, 0f, 0f}, Map.of(
                    "memoryId", 1002L, "userId", 7L, "orgRefId", 20L, "scope", "WORKFLOW",
                    "scopeKey", "wf-1", "missionId", "m-2", "tags", List.of("dev"), "expiresAt", 0L)));
            store.upsertPoint(new VectorStore.VectorPoint(pExpired, 1003L, new float[]{1f, 0f, 0f, 0f}, Map.of(
                    "memoryId", 1003L, "userId", 7L, "orgRefId", 10L, "scope", "ORG",
                    "scopeKey", "acme", "missionId", "m-1", "tags", List.of("ops"), "expiresAt", now - 1_000L)));

            var filter = new VectorStore.VectorSearchFilter(7L, 10L, "ORG", "acme", "m-1", null, List.of("ops"), now);
            var hits = store.search(new float[]{1f, 0f, 0f, 0f}, filter, 10, 0.5);
            assertThat(hits).extracting(VectorStore.VectorSearchHit::memoryId).containsExactly(1001L);

            // Update same point & verify
            store.upsertPoint(new VectorStore.VectorPoint(p1, 1001L, new float[]{0f, 1f, 0f, 0f}, Map.of(
                    "memoryId", 1001L, "userId", 7L, "orgRefId", 10L, "scope", "ORG",
                    "scopeKey", "acme", "missionId", "m-1", "tags", List.of("ops"), "expiresAt", 0L)));
            assertThat(store.search(new float[]{0f, 1f, 0f, 0f}, filter, 10, 0.5))
                    .extracting(VectorStore.VectorSearchHit::memoryId).containsExactly(1001L);
        }

        // 4. Restart persistence against the same isolated @TempDir
        try (GenericContainer<?> qdrant2 = newQdrant(storageDir)) {
            qdrant2.start();
            String url = "http://" + qdrant2.getHost() + ":" + qdrant2.getMappedPort(6333);
            QdrantVectorStore store = new QdrantVectorStore(props(url, TEST_API_KEY));
            store.ensureCollection(4, "Cosine");

            long now = System.currentTimeMillis();
            var filter = new VectorStore.VectorSearchFilter(7L, 10L, "ORG", "acme", "m-1", null, List.of("ops"), now);
            assertThat(store.search(new float[]{0f, 1f, 0f, 0f}, filter, 10, 0.5))
                    .extracting(VectorStore.VectorSearchHit::memoryId).containsExactly(1001L);

            // Delete & confirm gone
            store.deletePoint(QdrantVectorStore.stablePointId(1001L));
            assertThat(store.search(new float[]{0f, 1f, 0f, 0f}, filter, 10, 0.5)).isEmpty();
        }
    }

    private static GenericContainer<?> newQdrant(Path storageDir) {
        return new GenericContainer<>(DockerImageName.parse(QDRANT_IMAGE))
                .withExposedPorts(6333)
                .withEnv("QDRANT__SERVICE__API_KEY", TEST_API_KEY)
                .withEnv("QDRANT__TELEMETRY_DISABLED", "true")
                .withFileSystemBind(storageDir.toAbsolutePath().toString(), "/qdrant/storage", BindMode.READ_WRITE)
                .waitingFor(Wait.forHttp("/readyz")
                        .forPort(6333)
                        .withHeader("api-key", TEST_API_KEY)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(30)));
    }

    private static SemanticMemoryProperties props(String url, String apiKey) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(true);
        p.setQdrantUrl(url);
        p.setQdrantApiKey(apiKey);
        p.setCollectionName(COLLECTION);
        p.setQdrantTimeoutMs(5_000);
        return p;
    }
}
