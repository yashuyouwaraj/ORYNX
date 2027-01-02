package com.orynx.memory.semantic;

import com.orynx.memory.MemoryServiceApplication;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated combined real-infrastructure E2E verification for Phase 3.9.10:
 * MemoryServiceApplication -> PostgreSQL 17 (Flyway V1-V4) -> transactional outbox ->
 * LocalEmbeddingProvider (real HTTP/1.1 ONNX CPU) -> QdrantVectorStore (real Qdrant v1.13.6 + api-key) ->
 * SemanticMemoryService search, isolation, expiry, deletion, retry, dead-letter, fencing & disabled-state.
 *
 * <p>Gated by {@code ORYNX_FULL_INFRA_E2E=true}. Never logs secrets or raw canary text.
 */
@EnabledIfEnvironmentVariable(named = "ORYNX_FULL_INFRA_E2E", matches = "true")
public class SemanticMemoryFullRealInfraE2ETest {

    private static final String MODEL = "intfloat/multilingual-e5-small";
    private static final int DIMS = 384;
    private static final String COLLECTION = env("QDRANT_COLLECTION_NAME", "orynx_memories_e2e_3910");
    private static final String QDRANT_URL = env("QDRANT_URL", "http://orynx-e2e-3910-qdrant:6333");
    private static final String QDRANT_KEY = env("QDRANT_API_KEY", "");
    private static final String EMBED_URL = env("ORYNX_EMBED_BASE_URL", "http://local-embedding-service:8087/v1");
    private static final String EMBED_ORIGINS = env("ORYNX_EMBED_LOCAL_ALLOWED_ORIGINS", "http://local-embedding-service:8087");
    private static final String SERVICE_TOKEN = env("ORYNX_INTERNAL_SERVICE_AUTH_TOKEN", "");
    private static final String CANARY = "CANARY_3910_DO_NOT_LOG_PASSAGE";

    private static final AtomicBoolean USER_101_ORG_A_REVOKED = new AtomicBoolean(false);

    @Configuration
    static class SyntheticOwnershipConfig {
        @Bean
        @Primary
        ScopeOwnershipVerifier syntheticScopeOwnershipVerifier() {
            return new ScopeOwnershipVerifier() {
                @Override
                public boolean ownsWorkflow(Long userId, Long workflowId, String bearerToken) {
                    return userId != null && workflowId != null && workflowId > 0;
                }

                @Override
                public boolean ownsExecution(Long userId, Long executionId, Long workflowId, String bearerToken) {
                    return userId != null && executionId != null && executionId > 0;
                }

                @Override
                public boolean ownsAgent(Long userId, String agentKey, boolean requireActive, String bearerToken) {
                    return userId != null && agentKey != null && !agentKey.isBlank();
                }

                @Override
                public Long resolveAuthorizedOrgRefId(Long userId, String orgKey, Long assertedOrgRefId, String bearerToken) {
                    if (userId == null || userId <= 0) {
                        throw new UnauthorizedException("Missing user");
                    }
                    if ("org-susp".equals(orgKey) || Long.valueOf(3003L).equals(assertedOrgRefId)) {
                        throw new UnauthorizedException("Organization suspended");
                    }
                    if (userId == 101L) {
                        if (Long.valueOf(2002L).equals(assertedOrgRefId) || "org-b".equals(orgKey)) {
                            throw new UnauthorizedException("Cross-org denied");
                        }
                        if (USER_101_ORG_A_REVOKED.get()) {
                            if (Long.valueOf(1001L).equals(assertedOrgRefId) || "org-a".equals(orgKey)) {
                                throw new UnauthorizedException("Membership revoked");
                            }
                        }
                        if (orgKey == null && assertedOrgRefId == null) {
                            return 1001L;
                        }
                        if ("org-a".equals(orgKey) || Long.valueOf(1001L).equals(assertedOrgRefId)) {
                            return 1001L;
                        }
                        throw new UnauthorizedException("Unauthorized org");
                    }
                    if (userId == 202L) {
                        if (Long.valueOf(1001L).equals(assertedOrgRefId) || "org-a".equals(orgKey)) {
                            throw new UnauthorizedException("Cross-org denied");
                        }
                        if (orgKey == null && assertedOrgRefId == null) {
                            return 2002L;
                        }
                        if ("org-b".equals(orgKey) || Long.valueOf(2002L).equals(assertedOrgRefId)) {
                            return 2002L;
                        }
                        throw new UnauthorizedException("Unauthorized org");
                    }
                    if (userId == 303L) {
                        if (orgKey == null && assertedOrgRefId == null) {
                            throw new UnauthorizedException("Ambiguous organization context");
                        }
                        throw new UnauthorizedException("Unauthorized org");
                    }
                    if (userId == 404L) {
                        return null;
                    }
                    throw new UnauthorizedException("Unknown user");
                }

                @Override
                public Set<Long> filterAuthorizedOrgRefIds(Long userId, Set<Long> orgRefIds, String bearerToken) {
                    Set<Long> out = new HashSet<>();
                    if (orgRefIds == null) return out;
                    for (Long id : orgRefIds) {
                        try {
                            Long resolved = resolveAuthorizedOrgRefId(userId, null, id, bearerToken);
                            if (id.equals(resolved)) {
                                out.add(id);
                            }
                        } catch (UnauthorizedException ignored) {
                            // Fail closed.
                        }
                    }
                    return out;
                }
            };
        }
    }

    @Test
    void placeholderForJUnitDiscovery() {
        assertThat("true").isEqualTo(System.getenv("ORYNX_FULL_INFRA_E2E"));
    }

    public static void main(String[] args) {
        if (!"true".equals(System.getenv("ORYNX_FULL_INFRA_E2E"))) {
            System.out.println("SKIPPED: ORYNX_FULL_INFRA_E2E != true");
            return;
        }
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        int passed = 0;
        int failed = 0;
        ConfigurableApplicationContext ctx = null;
        try {
            ctx = new SpringApplicationBuilder(MemoryServiceApplication.class, SyntheticOwnershipConfig.class)
                    .web(WebApplicationType.NONE)
                    .properties(
                            "spring.jpa.hibernate.ddl-auto=validate",
                            "spring.flyway.enabled=true",
                            "spring.flyway.table=flyway_schema_history_memory",
                            "spring.flyway.baseline-on-migrate=true",
                            "spring.flyway.baseline-version=0",
                            "spring.flyway.validate-on-migrate=true",
                            "orynx.jwt.revocation.enabled=false",
                            "orynx.observability.metrics.enabled=false",
                            "orynx.memory.semantic.enabled=true",
                            "orynx.memory.semantic.indexer-enabled=false",
                            "orynx.memory.semantic.allowed-org-ref-ids=1001,2002",
                            "orynx.memory.semantic.embedding-provider=local",
                            "orynx.memory.semantic.embedding-base-url=" + EMBED_URL,
                            "orynx.memory.semantic.embedding-local-allowed-origins=" + EMBED_ORIGINS,
                            "orynx.memory.semantic.embedding-model=" + MODEL,
                            "orynx.memory.semantic.vector-dimensions=" + DIMS,
                            "orynx.memory.semantic.distance=Cosine",
                            "orynx.memory.semantic.qdrant-url=" + QDRANT_URL,
                            "orynx.memory.semantic.qdrant-api-key=" + QDRANT_KEY,
                            "orynx.memory.semantic.collection-name=" + COLLECTION,
                            "orynx.memory.semantic.outbox-max-attempts=5",
                            "orynx.internal.service-auth-token=" + SERVICE_TOKEN,
                            "logging.level.root=WARN",
                            "logging.level.org.flywaydb=INFO"
                    )
                    .run();

            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            MemoryService memoryService = ctx.getBean(MemoryService.class);
            SemanticMemoryService semanticService = ctx.getBean(SemanticMemoryService.class);
            MemoryEntryRepository memRepo = ctx.getBean(MemoryEntryRepository.class);
            MemoryVectorOutboxRepository outboxRepo = ctx.getBean(MemoryVectorOutboxRepository.class);
            EmbeddingProvider embedder = ctx.getBean(EmbeddingProvider.class);
            QdrantVectorStore qdrant = ctx.getBean(QdrantVectorStore.class);
            SemanticMemoryProperties props = ctx.getBean(SemanticMemoryProperties.class);
            PlatformTransactionManager txMgr = ctx.getBean(PlatformTransactionManager.class);
            ScopeOwnershipVerifier verifier = ctx.getBean(ScopeOwnershipVerifier.class);
            MemoryMetrics metrics = ctx.getBean(MemoryMetrics.class);
            HttpClient rawHttp = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();

            // 1. PG 17 & Flyway V1-V4
            runStep("step1_pg17_flyway_v1_v4", () -> {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT version, success FROM flyway_schema_history_memory WHERE version IS NOT NULL ORDER BY installed_rank");
                assertThat(rows).hasSize(4);
                for (int i = 1; i <= 4; i++) {
                    assertThat(String.valueOf(rows.get(i - 1).get("version"))).isEqualTo(String.valueOf(i));
                    assertThat(Boolean.TRUE.equals(rows.get(i - 1).get("success"))).isTrue();
                }
                List<String> cols = jdbc.queryForList(
                        "SELECT column_name FROM information_schema.columns WHERE table_name='memory_vector_outbox'", String.class);
                assertThat(cols).contains("failure_classification", "dead_lettered_at", "replayed_at", "claim_generation", "lease_expires_at");
                String statusChk = jdbc.queryForObject(
                        "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='chk_mem_vec_outbox_status'", String.class);
                assertThat(statusChk).contains("DEAD_LETTER");
                String failChk = jdbc.queryForObject(
                        "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='chk_mem_vec_outbox_fail_class'", String.class);
                assertThat(failChk).contains("RETRYABLE").contains("NON_RETRYABLE").contains("TERMINAL");
                Integer idxCount = jdbc.queryForObject(
                        "SELECT count(*) FROM pg_indexes WHERE indexname='idx_mem_vec_outbox_dead_letter'", Integer.class);
                assertThat(idxCount).isEqualTo(1);
                System.out.println("METRIC flyway_versions=1,2,3,4 v4_constraints=OK v4_partial_index=OK");
            });
            passed++;

            // 2. Qdrant auth & schema
            runStep("step2_qdrant_auth_and_schema", () -> {
                SemanticMemoryProperties badProps = cloneProps(props, "wrong-qdrant-key", QDRANT_URL);
                QdrantVectorStore badQdrant = new QdrantVectorStore(badProps);
                // Note: Qdrant v1.13.6 /readyz is unauthenticated (returns 200 regardless of api-key);
                // auth enforcement is strictly on /collections/** endpoints.
                assertThatThrownBy(() -> badQdrant.ensureCollection(DIMS, "Cosine"))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("HTTP 401");

                SemanticMemoryProperties noKeyProps = cloneProps(props, "", QDRANT_URL);
                assertThatThrownBy(() -> new QdrantVectorStore(noKeyProps).ensureCollection(DIMS, "Cosine"))
                        .isInstanceOf(IllegalStateException.class);

                assertThat(qdrant.isConfigured()).isTrue();
                assertThat(qdrant.healthCheck()).isTrue();
                qdrant.ensureCollection(DIMS, "Cosine");
                assertThatThrownBy(() -> qdrant.ensureCollection(128, "Cosine"))
                        .isInstanceOf(EmbeddingException.class)
                        .hasMessageContaining("dimension mismatch");
                assertThatThrownBy(() -> qdrant.ensureCollection(DIMS, "Dot"))
                        .isInstanceOf(EmbeddingException.class)
                        .hasMessageContaining("distance mismatch");
                System.out.println("METRIC qdrant_auth_401=OK qdrant_collection=" + COLLECTION + " dim=384 distance=Cosine");
            });
            passed++;

            // 3. Real local embedding inference & credential safety
            runStep("step3_local_embedding_and_cred_safety", () -> {
                assertThat(embedder.providerName()).isEqualTo("local");
                assertThat(embedder.modelName()).isEqualTo(MODEL);
                assertThat(embedder.dimensions()).isEqualTo(DIMS);

                long t0 = System.nanoTime();
                float[] vp = embedder.embedPassage("postgres connection pool failover guide");
                double passageMs = (System.nanoTime() - t0) / 1_000_000.0;
                double pNorm = assertUnitVec(vp, DIMS);

                long t1 = System.nanoTime();
                float[] vq = embedder.embedQuery("postgres connection pool failover guide");
                double queryMs = (System.nanoTime() - t1) / 1_000_000.0;
                double qNorm = assertUnitVec(vq, DIMS);
                assertThat(Arrays.equals(vp, vq)).isFalse();

                // Untrusted external host rejected before X-Service-Auth can be sent.
                assertThatThrownBy(() -> LocalEmbeddingProvider.validateTrustedEndpoint(
                        "https://integrate.api.nvidia.com/v1", EMBED_ORIGINS))
                        .isInstanceOf(EmbeddingException.class);
                System.out.printf(Locale.ROOT,
                        "METRIC embed_passage_ms=%.2f embed_query_ms=%.2f p_norm=%.6f q_norm=%.6f%n",
                        passageMs, queryMs, pNorm, qNorm);
            });
            passed++;

            // 4. End-to-end Create -> Outbox -> Embed -> Qdrant Upsert -> Search
            long[] orgAMemId = new long[1];
            runStep("step4_e2e_create_index_and_retrieve", () -> {
                MemoryUserContext.set(101L, "tok-101");
                var created = memoryService.upsert(upsertReq(
                        "org-a", "runbook.failover",
                        CANARY + " PostgreSQL primary replica failover procedure and pool tuning", null));
                orgAMemId[0] = created.entry().getId();
                MemoryEntry before = memRepo.findByIdAndUserId(orgAMemId[0], 101L).orElseThrow();
                assertThat(before.getEmbeddingStatus()).isEqualTo("PENDING");
                assertThat(outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "PENDING")).isEqualTo(1L);

                long idxStart = System.nanoTime();
                int drained = semanticService.processPendingOutboxBatch();
                double idxMs = (System.nanoTime() - idxStart) / 1_000_000.0;
                assertThat(drained).isEqualTo(1);

                MemoryEntry after = memRepo.findByIdAndUserId(orgAMemId[0], 101L).orElseThrow();
                assertThat(after.getEmbeddingStatus()).isEqualTo("INDEXED");
                assertThat(after.getEmbeddingModel()).isEqualTo(MODEL);
                assertThat(outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "COMPLETED")).isEqualTo(1L);

                // Independent Qdrant GET confirms point exists with non-secret payload (no valueJson).
                String pid = QdrantVectorStore.stablePointId(orgAMemId[0]);
                HttpResponse<String> qGet = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(QDRANT_URL + "/collections/" + COLLECTION + "/points/" + pid))
                                .header("api-key", QDRANT_KEY).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(qGet.statusCode()).isEqualTo(200);
                assertThat(qGet.body()).doesNotContain(CANARY).doesNotContain("valueJson");

                long sStart = System.nanoTime();
                var search = semanticService.search(new SemanticSearchRequest(
                        "How to fail over PostgreSQL primary replica", 1001L, MemoryScope.ORG,
                        null, null, null, null, 5, 0.25, true));
                double searchMs = (System.nanoTime() - sStart) / 1_000_000.0;
                assertThat(search.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .containsExactly(orgAMemId[0]);
                assertThat(search.results().get(0).orgRefId()).isEqualTo(1001L);
                System.out.printf(Locale.ROOT,
                        "METRIC e2e_index_ms=%.2f e2e_search_ms=%.2f top_score=%.4f%n",
                        idxMs, searchMs, search.results().get(0).finalScore());
                MemoryUserContext.clear();
            });
            passed++;

            // 5. Organization & tenant isolation (10 checks)
            runStep("step5_org_and_tenant_isolation", () -> {
                MemoryUserContext.set(202L, "tok-202");
                long orgBMemId = memoryService.upsert(upsertReq(
                        "org-b", "runbook.billing", "Quarterly invoice reconciliation workflow", null)).entry().getId();
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);

                var orgBRes = semanticService.search(new SemanticSearchRequest(
                        "invoice reconciliation", 2002L, null, null, null, null, null, 5, 0.25, false));
                assertThat(orgBRes.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .containsExactly(orgBMemId);
                assertThatThrownBy(() -> semanticService.search(new SemanticSearchRequest(
                        "failover", 1001L, null, null, null, null, null, 5, 0.25, false)))
                        .isInstanceOf(UnauthorizedException.class);

                MemoryUserContext.set(101L, "tok-101");
                var orgARes = semanticService.search(new SemanticSearchRequest(
                        "failover", 1001L, null, null, null, null, null, 5, 0.25, false));
                assertThat(orgARes.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .containsExactly(orgAMemId[0]);
                assertThatThrownBy(() -> semanticService.search(new SemanticSearchRequest(
                        "invoice", 2002L, null, null, null, null, null, 5, 0.25, false)))
                        .isInstanceOf(UnauthorizedException.class);

                // Forged Qdrant point (no PG row) must be dropped by PG post-verification.
                String forgedId = QdrantVectorStore.stablePointId(999_999L);
                qdrant.upsertPoint(new VectorStore.VectorPoint(forgedId, 999_999L, embedder.embedPassage("failover"),
                        Map.of("memoryId", 999_999L, "userId", 101L, "orgRefId", 1001L, "scope", "ORG",
                                "scopeKey", "org-a", "memoryKey", "forged", "expiresAt", 0L)));
                var afterForge = semanticService.search(new SemanticSearchRequest(
                        "failover", 1001L, null, null, null, null, null, 10, 0.2, false));
                assertThat(afterForge.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .doesNotContain(999_999L);
                qdrant.deletePoint(forgedId);

                // Suspended org
                assertThatThrownBy(() -> semanticService.reindexCurrentUser("org-susp", 3003L))
                        .isInstanceOf(UnauthorizedException.class);

                // Revoked membership (vector still in Qdrant, PG + verifier blocks access)
                USER_101_ORG_A_REVOKED.set(true);
                try {
                    assertThatThrownBy(() -> semanticService.search(new SemanticSearchRequest(
                            "failover", 1001L, null, null, null, null, null, 5, 0.25, false)))
                            .isInstanceOf(UnauthorizedException.class);
                    var nullOrgRevoked = semanticService.search(new SemanticSearchRequest(
                            "failover", null, null, null, null, null, null, 5, 0.25, false));
                    assertThat(nullOrgRevoked.results()).isEmpty();
                } finally {
                    USER_101_ORG_A_REVOKED.set(false);
                }

                // Missing org (user 404) & ambiguous org (user 303)
                MemoryUserContext.set(404L, "tok-404");
                assertThatThrownBy(() -> semanticService.getStatusForCurrentUser(null, null))
                        .isInstanceOf(UnauthorizedException.class);
                assertThatThrownBy(() -> semanticService.reindexCurrentUser(null, null))
                        .isInstanceOf(UnauthorizedException.class);

                MemoryUserContext.set(303L, "tok-303");
                assertThatThrownBy(() -> semanticService.getStatusForCurrentUser(null, null))
                        .isInstanceOf(UnauthorizedException.class);
                assertThatThrownBy(() -> semanticService.reindexCurrentUser(null, null))
                        .isInstanceOf(UnauthorizedException.class);

                // Scoped status isolation
                MemoryUserContext.set(101L, "tok-101");
                var statusA = semanticService.getStatusForCurrentUser("org-a", null);
                assertThat(statusA.scopedOrgRefId()).isEqualTo(1001L);
                assertThat(statusA.outboxCompleted()).isEqualTo(1L);
                assertThatThrownBy(() -> semanticService.getStatusForCurrentUser("org-b", 2002L))
                        .isInstanceOf(UnauthorizedException.class);

                // Authorized reindex queues only Org A row
                assertThat(semanticService.reindexCurrentUser("org-a", null).queuedCount()).isEqualTo(1);
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);
                MemoryUserContext.clear();
                System.out.println("METRIC isolation_checks=10 status=PASS");
            });
            passed++;

            // 6. Expiry & deletion lifecycle
            runStep("step6_expiry_and_deletion", () -> {
                MemoryUserContext.set(101L, "tok-101");
                long expId = memoryService.upsert(upsertReq(
                        "org-a", "temp.expiring", "ephemeral failover diagnostic token note", 2L)).entry().getId();
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);

                var beforeExp = semanticService.search(new SemanticSearchRequest(
                        "ephemeral failover diagnostic", 1001L, null, null, null, null, null, 10, 0.25, false));
                assertThat(beforeExp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .contains(expId);

                Thread.sleep(2_300L);
                var afterExp = semanticService.search(new SemanticSearchRequest(
                        "ephemeral failover diagnostic", 1001L, null, null, null, null, null, 10, 0.25, false));
                assertThat(afterExp.results()).extracting(SemanticMemoryDtos.SemanticSearchResultItem::memoryId)
                        .doesNotContain(expId);

                // Delete indexed memory -> PG gone + DELETE outbox -> Qdrant 404
                memoryService.delete(orgAMemId[0]);
                assertThat(memRepo.findByIdAndUserId(orgAMemId[0], 101L)).isEmpty();
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);

                String delPid = QdrantVectorStore.stablePointId(orgAMemId[0]);
                HttpResponse<String> qDelGet = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(QDRANT_URL + "/collections/" + COLLECTION + "/points/" + delPid))
                                .header("api-key", QDRANT_KEY).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(qDelGet.statusCode()).isEqualTo(404);

                // Stale UPSERT outbox row for deleted memory must NOT resurrect Qdrant point.
                long now = System.currentTimeMillis();
                jdbc.update(
                        "INSERT INTO memory_vector_outbox (event_id, memory_id, user_id, org_ref_id, operation, status, attempts, next_attempt_at, claim_generation, created_at, updated_at) " +
                                "VALUES (?, ?, 101, 1001, 'UPSERT', 'PENDING', 0, ?, 0, ?, ?)",
                        "stale-upsert-" + now, orgAMemId[0], now - 10, now, now);
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);
                HttpResponse<String> qStillGone = rawHttp.send(
                        HttpRequest.newBuilder(URI.create(QDRANT_URL + "/collections/" + COLLECTION + "/points/" + delPid))
                                .header("api-key", QDRANT_KEY).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(qStillGone.statusCode()).isEqualTo(404);
                MemoryUserContext.clear();
                System.out.println("METRIC expiry_excluded=OK delete_qdrant_404=OK stale_upsert_no_resurrection=OK");
            });
            passed++;

            // 7. Retry, dead-letter, replay & stale-worker fencing on real PG 17
            runStep("step7_retry_dead_letter_replay_and_fencing", () -> {
                MemoryUserContext.set(101L, "tok-101");
                long retryId = memoryService.upsert(upsertReq(
                        "org-a", "retry.test", "retryable vector index verification", null)).entry().getId();

                // 7a. Retryable failure (bad Qdrant key) -> FAILED (RETRYABLE), then recover.
                QdrantVectorStore badStore = new QdrantVectorStore(cloneProps(props, "bad-qdrant-key", QDRANT_URL));
                SemanticMemoryService failingSvc = new SemanticMemoryService(memRepo, outboxRepo, embedder, badStore, props, metrics);
                ReflectionTestUtils.setField(failingSvc, "ownershipVerifier", verifier);
                ReflectionTestUtils.setField(failingSvc, "transactionManager", txMgr);
                assertThat(failingSvc.processPendingOutboxBatch()).isZero();
                String retryStatus = jdbc.queryForObject(
                        "SELECT status || ':' || failure_classification || ':' || attempts FROM memory_vector_outbox WHERE memory_id=? ORDER BY id DESC LIMIT 1",
                        String.class, retryId);
                assertThat(retryStatus).isEqualTo("FAILED:RETRYABLE:1");

                jdbc.update("UPDATE memory_vector_outbox SET next_attempt_at=? WHERE memory_id=? AND status='FAILED'",
                        System.currentTimeMillis() - 10, retryId);
                assertThat(semanticService.processPendingOutboxBatch()).isEqualTo(1);

                // 7b. Non-retryable failure (>512 tokens -> real Python HTTP 413) -> direct DEAD_LETTER (NON_RETRYABLE).
                String tooLong = "token ".repeat(600).trim();
                long nrId = memoryService.upsert(upsertReq("org-a", "nonretry.413", tooLong, null)).entry().getId();
                assertThat(semanticService.processPendingOutboxBatch()).isZero();
                Map<String, Object> nrRow = jdbc.queryForMap(
                        "SELECT id, status, failure_classification, attempts, dead_lettered_at FROM memory_vector_outbox WHERE memory_id=? ORDER BY id DESC LIMIT 1",
                        nrId);
                assertThat(nrRow.get("status")).isEqualTo("DEAD_LETTER");
                assertThat(nrRow.get("failure_classification")).isEqualTo("NON_RETRYABLE");
                assertThat(nrRow.get("dead_lettered_at")).isNotNull();
                assertThat(((Number) nrRow.get("attempts")).intValue()).isEqualTo(1);

                // Authorized replay resets DEAD_LETTER -> PENDING with incremented claim_generation.
                long nrOutboxId = ((Number) nrRow.get("id")).longValue();
                MemoryUserContext.set(202L, "tok-202");
                assertThatThrownBy(() -> semanticService.replayDeadLetterForCurrentUser(nrOutboxId, "org-a", 1001L))
                        .isInstanceOf(UnauthorizedException.class);
                MemoryUserContext.set(101L, "tok-101");
                assertThat(semanticService.replayDeadLetterForCurrentUser(nrOutboxId, "org-a", null)).isTrue();
                Map<String, Object> replayed = jdbc.queryForMap(
                        "SELECT status, attempts, replayed_at, claim_generation FROM memory_vector_outbox WHERE id=?",
                        nrOutboxId);
                assertThat(replayed.get("status")).isEqualTo("PENDING");
                assertThat(((Number) replayed.get("attempts")).intValue()).isZero();
                assertThat(replayed.get("replayed_at")).isNotNull();
                assertThat(((Number) replayed.get("claim_generation")).longValue()).isGreaterThanOrEqualTo(2L);
                // Re-drain returns it cleanly to DEAD_LETTER so it won't interfere with later steps.
                semanticService.processPendingOutboxBatch();

                // 7c. Retry exhaustion (attempts=4/5 + retryable failure -> DEAD_LETTER TERMINAL).
                long exMemId = memoryService.upsert(upsertReq("org-a", "exhaust.test", "exhaustion payload", null)).entry().getId();
                jdbc.update("UPDATE memory_vector_outbox SET attempts=4 WHERE memory_id=? AND status='PENDING'", exMemId);
                failingSvc.processPendingOutboxBatch();
                String exState = jdbc.queryForObject(
                        "SELECT status || ':' || failure_classification FROM memory_vector_outbox WHERE memory_id=? ORDER BY id DESC LIMIT 1",
                        String.class, exMemId);
                assertThat(exState).isEqualTo("DEAD_LETTER:TERMINAL");

                // 7d. Stale worker lease expiry + claim_generation fencing.
                long now = System.currentTimeMillis();
                String evId = "fence-test-" + now;
                jdbc.update(
                        "INSERT INTO memory_vector_outbox (event_id, memory_id, user_id, org_ref_id, operation, status, attempts, next_attempt_at, claim_generation, created_at, updated_at) " +
                                "VALUES (?, ?, 101, 1001, 'DELETE', 'PENDING', 0, ?, 0, ?, ?)",
                        evId, retryId, now - 10, now, now);
                TransactionTemplate tx = new TransactionTemplate(txMgr);
                List<MemoryVectorOutboxEntry> cA = tx.execute(s -> outboxRepo.claimDueBatch(5, now, 1, "worker-a", now + 10_000L));
                assertThat(cA).hasSize(1);
                long fid = cA.get(0).getId();
                long genA = cA.get(0).getClaimGeneration();
                // Backdate lease to force expiry, recover, reclaim as worker-b.
                jdbc.update("UPDATE memory_vector_outbox SET lease_expires_at=? WHERE id=?", now - 5_000L, fid);
                int rec = tx.execute(s -> outboxRepo.recoverExpiredLeases(now));
                assertThat(rec).isGreaterThanOrEqualTo(1);
                List<MemoryVectorOutboxEntry> cB = tx.execute(s -> outboxRepo.claimDueBatch(5, now, 1, "worker-b", now + 30_000L));
                assertThat(cB).hasSize(1);
                long genB = cB.get(0).getClaimGeneration();
                assertThat(genB).isGreaterThan(genA);
                int staleDone = tx.execute(s -> outboxRepo.finalizeCompleted(fid, genA, now));
                int staleDl = tx.execute(s -> outboxRepo.finalizeDeadLetter(fid, genA, "TERMINAL", "stale", now));
                int validDone = tx.execute(s -> outboxRepo.finalizeCompleted(fid, genB, now));
                assertThat(staleDone).isZero();
                assertThat(staleDl).isZero();
                assertThat(validDone).isEqualTo(1);
                MemoryUserContext.clear();
                System.out.println("METRIC retry_recover=OK nonretry_413_dl=OK exhausted_dl=OK replay_auth=OK fencing=OK");
            });
            passed++;

            // 8. Disabled-state safety in isolated instance
            runStep("step8_disabled_state_safety", () -> {
                SemanticMemoryProperties disabledProps = cloneProps(props, QDRANT_KEY, QDRANT_URL);
                disabledProps.setEnabled(false);
                SemanticMemoryService disabledSvc = new SemanticMemoryService(
                        memRepo, outboxRepo, embedder, qdrant, disabledProps, metrics);
                ReflectionTestUtils.setField(disabledSvc, "ownershipVerifier", verifier);
                ReflectionTestUtils.setField(disabledSvc, "transactionManager", txMgr);

                MemoryEntry unindexed = memRepo.saveAndFlush(MemoryEntry.builder()
                        .userId(101L).orgRefId(1001L).scope(MemoryScope.ORG).scopeKey("org-a")
                        .memoryKey("dis.unindexed").valueJson("{\"k\":1}").embeddingStatus("PENDING")
                        .createdAt(System.currentTimeMillis()).updatedAt(System.currentTimeMillis()).build());
                long beforeCount = outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "PENDING");
                disabledSvc.enqueueIndexOperation(unindexed, "UPSERT");
                disabledSvc.enqueueIndexOperation(unindexed, "DELETE");
                assertThat(outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "PENDING")).isEqualTo(beforeCount);

                MemoryEntry indexed = memRepo.saveAndFlush(MemoryEntry.builder()
                        .userId(101L).orgRefId(1001L).scope(MemoryScope.ORG).scopeKey("org-a")
                        .memoryKey("dis.indexed").valueJson("{\"k\":2}").embeddingStatus("INDEXED")
                        .indexedAt(System.currentTimeMillis())
                        .createdAt(System.currentTimeMillis()).updatedAt(System.currentTimeMillis()).build());
                disabledSvc.enqueueIndexOperation(indexed, "DELETE");
                assertThat(outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "PENDING")).isEqualTo(beforeCount + 1);
                assertThat(disabledSvc.processPendingOutboxBatch()).isZero();
                assertThat(outboxRepo.countByUserIdAndOrgRefIdAndStatus(101L, 1001L, "PENDING")).isEqualTo(beforeCount + 1);
                // Re-enabled drains the preserved DELETE cleanly.
                assertThat(semanticService.processPendingOutboxBatch()).isGreaterThanOrEqualTo(1);
                System.out.println("METRIC disabled_upsert_suppressed=OK disabled_indexed_delete_preserved=OK reenable_drained=OK");
            });
            passed++;

            System.out.printf(Locale.ROOT, "SUMMARY total=%d passed=%d failed=%d%n", passed + failed, passed, failed);
        } catch (Throwable ex) {
            failed++;
            System.out.printf("FAILURE_DETAIL %s: %s%n", ex.getClass().getSimpleName(), ex.getMessage());
            ex.printStackTrace(System.out);
            System.out.printf(Locale.ROOT, "SUMMARY total=%d passed=%d failed=%d%n", passed + failed, passed, failed);
        } finally {
            MemoryUserContext.clear();
            if (ctx != null) {
                ctx.close();
            }
        }
        System.exit(failed == 0 && passed > 0 ? 0 : 1);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void runStep(String name, ThrowingRunnable r) throws Exception {
        long s = System.nanoTime();
        r.run();
        double ms = (System.nanoTime() - s) / 1_000_000.0;
        System.out.printf(Locale.ROOT, "STEP %s => PASS (%.1f ms)%n", name, ms);
    }

    private static UpsertMemoryRequest upsertReq(String orgKey, String key, String summary, Long ttlSeconds) {
        UpsertMemoryRequest r = new UpsertMemoryRequest();
        r.setScope(MemoryScope.ORG);
        r.setScopeKey(orgKey);
        r.setOrgKey(orgKey);
        r.setMemoryKey(key);
        r.setValue(Map.of("summary", summary));
        r.setTags(List.of("e2e3910"));
        r.setTtlSeconds(ttlSeconds);
        return r;
    }

    private static SemanticMemoryProperties cloneProps(SemanticMemoryProperties src, String qdrantKey, String qdrantUrl) {
        SemanticMemoryProperties p = new SemanticMemoryProperties();
        p.setEnabled(src.isEnabled());
        p.setIndexerEnabled(false);
        p.setQdrantUrl(qdrantUrl);
        p.setQdrantApiKey(qdrantKey);
        p.setCollectionName(src.getCollectionName());
        p.setDistance(src.getDistance());
        p.setEmbeddingProvider(src.getEmbeddingProvider());
        p.setEmbeddingBaseUrl(src.getEmbeddingBaseUrl());
        p.setEmbeddingLocalAllowedOrigins(src.getEmbeddingLocalAllowedOrigins());
        p.setEmbeddingModel(src.getEmbeddingModel());
        p.setVectorDimensions(src.getVectorDimensions());
        p.setOutboxMaxAttempts(src.getOutboxMaxAttempts());
        p.setOutboxBatchSize(src.getOutboxBatchSize());
        p.setOutboxLeaseDurationMs(src.getOutboxLeaseDurationMs());
        return p;
    }

    private static double assertUnitVec(float[] vec, int dims) {
        assertThat(vec).isNotNull().hasSize(dims);
        double sq = 0.0;
        for (float v : vec) {
            assertThat(Float.isFinite(v)).isTrue();
            sq += (double) v * (double) v;
        }
        double norm = Math.sqrt(sq);
        assertThat(Math.abs(norm - 1.0)).isLessThan(1e-3);
        return norm;
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
