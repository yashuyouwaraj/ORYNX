package com.orynx.memory.semantic;

import com.orynx.memory.config.PrometheusMetricsServer;
import com.orynx.memory.metrics.MemoryMetrics;
import io.micrometer.core.instrument.Meter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.yaml.snakeyaml.Yaml;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class SemanticMemoryPhase3914MonitoringVerificationTest {

    private static final Pattern ORYNX_METRIC_PATTERN = Pattern.compile("\\b(orynx_[a-z0-9_]+)\\b");
    private static final Set<String> FORBIDDEN_LABELS = Set.of(
            "userId", "user_id", "orgId", "org_id", "orgRefId", "org_ref_id",
            "tenantId", "tenant_id", "missionId", "mission_id", "memoryKey", "memory_key",
            "query", "token", "secret", "password", "api_key"
    );

    private static final Set<String> EXPECTED_SEMANTIC_ALERTS = Set.of(
            "SemanticEmbeddingFailureRateHigh",
            "SemanticEmbeddingLatencyHigh",
            "LocalEmbeddingModelNotReady",
            "QdrantRequestFailuresDetected",
            "QdrantLatencyHigh",
            "SemanticOutboxBacklogHigh",
            "SemanticOutboxOldestEventStale",
            "SemanticOutboxDeadLetterDetected",
            "SemanticOutboxRetryRateElevated",
            "SemanticSearchLatencyHigh",
            "SemanticSearchErrorsElevated",
            "SemanticAuthDenialSpike"
    );

    @Test
    @SuppressWarnings("unchecked")
    void prometheusConfigsAndComposeTopologyAreStructurallyValidAndSecretFree() throws Exception {
        Yaml yaml = new Yaml();
        Map<String, Object> compose = yaml.load(
                Files.readString(Path.of("..", "..", "docker-compose.yml"), StandardCharsets.UTF_8));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");

        for (String promFile : List.of("prometheus.yml", "prometheus.multi-execution.yml")) {
            String raw = Files.readString(Path.of("..", "..", "monitoring", "prometheus", promFile), StandardCharsets.UTF_8);
            assertThat(raw).doesNotContain("api-key").doesNotContain("X-Service-Auth").doesNotContain("Bearer ");

            Map<String, Object> doc = yaml.load(raw);
            Map<String, Object> global = (Map<String, Object>) doc.get("global");
            assertThat(global).containsEntry("scrape_interval", "15s").containsEntry("evaluation_interval", "15s");
            assertThat((List<String>) doc.get("rule_files")).contains("/etc/prometheus/rules/*.yml");

            List<Map<String, Object>> scrapeConfigs = (List<Map<String, Object>>) doc.get("scrape_configs");
            Set<String> seenJobs = new HashSet<>();
            Map<String, Map<String, Object>> jobs = new LinkedHashMap<>();
            for (Map<String, Object> j : scrapeConfigs) {
                String name = String.valueOf(j.get("job_name"));
                assertThat(seenJobs.add(name)).as("duplicate job_name %s in %s", name, promFile).isTrue();
                jobs.put(name, j);
            }

            Map<String, Object> backend = jobs.get("orynx-backend");
            assertThat(backend).isNotNull().containsEntry("metrics_path", "/metrics");
            List<Map<String, Object>> beStatics = (List<Map<String, Object>>) backend.get("static_configs");
            assertThat((List<String>) beStatics.get(0).get("targets")).contains("memory-service:9100");

            Map<String, Object> embed = jobs.get("local-embedding-service");
            assertThat(embed).isNotNull()
                    .containsEntry("metrics_path", "/metrics")
                    .containsEntry("scrape_interval", "15s");
            List<Map<String, Object>> embStatics = (List<Map<String, Object>>) embed.get("static_configs");
            assertThat((List<String>) embStatics.get(0).get("targets")).containsExactly("local-embedding-service:8087");
            assertThat((Map<String, Object>) embStatics.get(0).get("labels"))
                    .containsEntry("service", "local-embedding-service");
        }

        // Cross-check Compose service definitions (no public ports, internal monitoring network)
        Map<String, Object> memSvc = (Map<String, Object>) services.get("memory-service");
        assertThat(memSvc).doesNotContainKey("ports");
        assertThat((List<String>) memSvc.get("expose")).contains("8086", "9100");
        assertThat((List<String>) memSvc.get("networks")).contains("orynx-backend", "orynx-monitoring");
        Map<String, Object> memEnv = (Map<String, Object>) memSvc.get("environment");
        assertThat(memEnv).containsEntry("ORYNX_OBSERVABILITY_METRICS_ENABLED", "true")
                .containsEntry("ORYNX_OBSERVABILITY_METRICS_PORT", "9100");

        Map<String, Object> embSvc = (Map<String, Object>) services.get("local-embedding-service");
        assertThat(embSvc).doesNotContainKey("ports")
                .containsEntry("read_only", true);
        assertThat((List<String>) embSvc.get("cap_drop")).contains("ALL");
        assertThat((List<String>) embSvc.get("security_opt")).contains("no-new-privileges:true");
        assertThat((List<String>) embSvc.get("expose")).containsExactly("8087");
        assertThat((List<String>) embSvc.get("networks")).contains("orynx-backend", "orynx-monitoring");

        Map<String, Object> qdrant = (Map<String, Object>) services.get("qdrant");
        assertThat(qdrant).doesNotContainKey("ports");
        assertThat((List<String>) qdrant.get("expose")).contains("6333");
        assertThat((List<String>) qdrant.get("networks")).containsExactly("orynx-backend");

        Map<String, Object> promSvc = (Map<String, Object>) services.get("prometheus");
        assertThat((List<String>) promSvc.get("volumes"))
                .contains("./monitoring/prometheus/prometheus.yml:/etc/prometheus/prometheus.yml:ro")
                .contains("./monitoring/prometheus/rules:/etc/prometheus/rules:ro");
        assertThat((List<String>) promSvc.get("networks")).contains("orynx-monitoring");
    }

    @Test
    @SuppressWarnings("unchecked")
    void semanticAlertsAndAlertmanagerMatchRealPrometheusScrapeAndBoundedLabels() throws Exception {
        Yaml yaml = new Yaml();
        Map<String, Object> rulesDoc = yaml.load(
                Files.readString(Path.of("..", "..", "monitoring", "prometheus", "rules", "alert-rules.yml"), StandardCharsets.UTF_8));
        List<Map<String, Object>> groups = (List<Map<String, Object>>) rulesDoc.get("groups");

        Set<String> allAlertNames = new HashSet<>();
        Map<String, Object> semanticGroup = null;
        for (Map<String, Object> g : groups) {
            if ("orynx_semantic_memory_alerts".equals(g.get("name"))) {
                semanticGroup = g;
            }
            for (Map<String, Object> r : (List<Map<String, Object>>) g.get("rules")) {
                if (r.containsKey("alert")) {
                    String alertName = String.valueOf(r.get("alert"));
                    assertThat(allAlertNames.add(alertName)).as("duplicate alert %s", alertName).isTrue();
                }
            }
        }
        assertThat(semanticGroup).isNotNull();
        List<Map<String, Object>> semRules = (List<Map<String, Object>>) semanticGroup.get("rules");
        assertThat(semRules).hasSize(12);

        Set<String> foundSemanticAlerts = new HashSet<>();
        Set<String> referencedMemoryMetrics = new TreeSet<>();
        Set<String> referencedEmbedMetrics = new TreeSet<>();

        for (Map<String, Object> r : semRules) {
            String alert = String.valueOf(r.get("alert"));
            String expr = String.valueOf(r.get("expr"));
            String dur = String.valueOf(r.get("for"));
            Map<String, Object> labels = (Map<String, Object>) r.get("labels");
            Map<String, Object> ann = (Map<String, Object>) r.get("annotations");

            foundSemanticAlerts.add(alert);
            assertThat(dur).matches("^[0-9]+[smhd]$");
            assertThat(expr).isNotBlank();
            assertBalanced(expr, '(', ')', alert);
            assertBalanced(expr, '{', '}', alert);
            assertThat(String.valueOf(labels.get("severity"))).isIn("warning", "critical");
            assertThat(labels.keySet()).doesNotContainAnyElementsOf(FORBIDDEN_LABELS);
            assertThat(String.valueOf(ann.get("summary"))).isNotBlank();
            assertThat(String.valueOf(ann.get("description"))).isNotBlank();
            assertThat(String.valueOf(ann.get("impact"))).isNotBlank();
            assertThat(String.valueOf(ann.get("runbook_url"))).isNotBlank();

            Matcher m = ORYNX_METRIC_PATTERN.matcher(expr);
            while (m.find()) {
                String name = m.group(1);
                if (name.startsWith("orynx_memory_")) {
                    referencedMemoryMetrics.add(name);
                } else if (name.startsWith("orynx_local_embed_")) {
                    referencedEmbedMetrics.add(name);
                }
            }
        }
        assertThat(foundSemanticAlerts).isEqualTo(EXPECTED_SEMANTIC_ALERTS);

        // Verify real PrometheusMeterRegistry.scrape() exports every referenced memory-service metric
        PrometheusMeterRegistry promRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MemoryMetrics metrics = new MemoryMetrics(promRegistry);

        String idleScrape = promRegistry.scrape();
        assertThat(idleScrape)
                .contains("orynx_memory_index_outbox_pending 0.0")
                .contains("orynx_memory_index_outbox_dead_letter 0.0")
                .contains("orynx_memory_index_outbox_oldest_pending_age_seconds 0.0")
                .contains("orynx_memory_index_last_success_timestamp_seconds 0.0");

        metrics.recordEmbedding("index", 15_000_000L, "timeout");
        metrics.recordQdrant("search", 8_000_000L);
        metrics.recordQdrantError("search", "auth");
        metrics.recordSemanticSearch(20_000_000L, "unavailable");
        metrics.recordSemanticAuthDenial("index");
        metrics.recordSemanticAuthDenial("search");
        metrics.recordIndexOutbox("dead_letter", "upsert");
        metrics.recordIndexRetry();
        metrics.recordExpiredLeasesRecovered(1);
        metrics.recordClaimConflict();
        metrics.recordStaleFinalizationRejected();
        metrics.recordSearchResults(2);
        metrics.updateOutboxBacklog(3L, 1L, 45L);

        String activeScrape = promRegistry.scrape();
        for (String metricName : referencedMemoryMetrics) {
            assertThat(activeScrape).as("missing scraped metric %s", metricName).contains(metricName);
        }
        assertThat(activeScrape).contains("orynx_memory_semantic_auth_denials_total{operation=\"index\"} 1.0");

        // Verify bounded labels across all registered meters
        for (Meter meter : promRegistry.getMeters()) {
            meter.getId().getTags().forEach(t ->
                    assertThat(FORBIDDEN_LABELS).doesNotContain(t.getKey()));
        }

        // Verify local-embedding-service exposes health & referenced metric
        String embedMain = Files.readString(
                Path.of("..", "..", "services", "local-embedding-service", "app", "main.py"), StandardCharsets.UTF_8);
        assertThat(embedMain).contains("\"/health/live\"").contains("\"/health/ready\"").contains("\"/metrics\"");
        for (String metricName : referencedEmbedMetrics) {
            assertThat(embedMain).contains(metricName);
        }

        // Alertmanager config parses cleanly and routes critical + warning
        Map<String, Object> am = yaml.load(
                Files.readString(Path.of("..", "..", "monitoring", "alertmanager", "alertmanager.yml"), StandardCharsets.UTF_8));
        Map<String, Object> route = (Map<String, Object>) am.get("route");
        assertThat((List<Map<String, Object>>) route.get("routes")).isNotEmpty();
    }

    @Test
    void prometheusMetricsServerRestrictsScrapeClientsToLoopbackAndMonitoringSubnet() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        PrometheusMetricsServer server = new PrometheusMetricsServer(registry);
        ReflectionTestUtils.setField(server, "networkPrefix", "172.29.22.");

        assertThat(ReflectionTestUtils.<Boolean>invokeMethod(server, "isAllowedAddress", InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(ReflectionTestUtils.<Boolean>invokeMethod(server, "isAllowedAddress", InetAddress.getByName("172.29.22.10"))).isTrue();
        assertThat(ReflectionTestUtils.<Boolean>invokeMethod(server, "isAllowedAddress", InetAddress.getByName("10.0.0.5"))).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void rulesTestFileCoversAllTwelveSemanticAlertsWithPositiveNegativeAndBoundedLabels() throws Exception {
        Yaml yaml = new Yaml();
        Map<String, Object> doc = yaml.load(
                Files.readString(Path.of("..", "..", "monitoring", "prometheus", "tests", "rules-test.yml"), StandardCharsets.UTF_8));
        List<String> ruleFiles = (List<String>) doc.get("rule_files");
        assertThat(ruleFiles)
                .contains("/etc/prometheus/rules/slo-recording-rules.yml", "/etc/prometheus/rules/alert-rules.yml");

        List<Map<String, Object>> tests = (List<Map<String, Object>>) doc.get("tests");
        Set<String> positiveAlerts = new HashSet<>();
        Set<String> negativeAlerts = new HashSet<>();
        boolean localEmbedDownTested = false;

        for (Map<String, Object> testCase : tests) {
            List<Map<String, Object>> inputSeries = (List<Map<String, Object>>) testCase.get("input_series");
            if (inputSeries != null) {
                for (Map<String, Object> s : inputSeries) {
                    String seriesExpr = String.valueOf(s.get("series"));
                    for (String forbidden : FORBIDDEN_LABELS) {
                        assertThat(seriesExpr).doesNotContain(forbidden + "=");
                    }
                    assertThat(seriesExpr).doesNotContain("workflowId=");
                }
            }
            List<Map<String, Object>> alertTests = (List<Map<String, Object>>) testCase.get("alert_rule_test");
            if (alertTests == null) {
                continue;
            }
            for (Map<String, Object> at : alertTests) {
                String name = String.valueOf(at.get("alertname"));
                List<Map<String, Object>> exp = (List<Map<String, Object>>) at.get("exp_alerts");
                if (exp != null && !exp.isEmpty()) {
                    positiveAlerts.add(name);
                    for (Map<String, Object> ea : exp) {
                        Map<String, Object> expLabels = (Map<String, Object>) ea.get("exp_labels");
                        assertThat(expLabels.keySet()).doesNotContainAnyElementsOf(FORBIDDEN_LABELS);
                        if ("PrometheusTargetDown".equals(name)
                                && "local-embedding-service:8087".equals(String.valueOf(expLabels.get("instance")))) {
                            localEmbedDownTested = true;
                        }
                    }
                } else {
                    negativeAlerts.add(name);
                }
            }
        }

        assertThat(positiveAlerts).containsAll(EXPECTED_SEMANTIC_ALERTS);
        assertThat(negativeAlerts).containsAll(EXPECTED_SEMANTIC_ALERTS);
        assertThat(localEmbedDownTested).isTrue();
    }

    @Test
    void outboxGaugesRefreshOnPreservedDisabledDeleteAndAuthorizedReplayWithoutPolling() {
        PrometheusMeterRegistry promRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MemoryMetrics metrics = new MemoryMetrics(promRegistry);
        MemoryVectorOutboxRepository outboxRepo = mock(MemoryVectorOutboxRepository.class);
        com.orynx.memory.security.ScopeOwnershipVerifier verifier =
                mock(com.orynx.memory.security.ScopeOwnershipVerifier.class);

        SemanticMemoryProperties props = new SemanticMemoryProperties();
        props.setEnabled(false);
        props.setAllowedOrgRefIds(List.of("100"));

        SemanticMemoryService svc = new SemanticMemoryService(
                mock(com.orynx.memory.repository.MemoryEntryRepository.class),
                outboxRepo,
                mock(EmbeddingProvider.class),
                mock(VectorStore.class),
                props,
                metrics
        );
        ReflectionTestUtils.setField(svc, "ownershipVerifier", verifier);

        // 1. Disabled UPSERT does NOT touch outboxRepository (no extra DB query).
        com.orynx.memory.domain.MemoryEntry unindexed = com.orynx.memory.domain.MemoryEntry.builder()
                .id(1L).userId(7L).orgRefId(100L)
                .scope(com.orynx.memory.domain.MemoryScope.ORG).scopeKey("org-100").memoryKey("k1")
                .valueJson("{}").embeddingStatus("PENDING").build();
        svc.enqueueIndexOperation(unindexed, "UPSERT");
        verifyNoInteractions(outboxRepo);

        // 2. Preserved DELETE for previously indexed row refreshes gauges immediately even while disabled.
        long oldest = System.currentTimeMillis() - 120_000L;
        when(outboxRepo.countByStatus("PENDING")).thenReturn(1L);
        when(outboxRepo.countByStatus("DEAD_LETTER")).thenReturn(2L);
        when(outboxRepo.findOldestPendingCreatedAt()).thenReturn(oldest);

        com.orynx.memory.domain.MemoryEntry indexed = com.orynx.memory.domain.MemoryEntry.builder()
                .id(2L).userId(7L).orgRefId(100L)
                .scope(com.orynx.memory.domain.MemoryScope.ORG).scopeKey("org-100").memoryKey("k2")
                .valueJson("{}").embeddingStatus("INDEXED").indexedAt(oldest).build();
        svc.enqueueIndexOperation(indexed, "DELETE");

        assertThat(promRegistry.find("orynx.memory.index.outbox.pending").gauge().value()).isEqualTo(1.0);
        assertThat(promRegistry.find("orynx.memory.index.outbox.dead_letter").gauge().value()).isEqualTo(2.0);
        assertThat(promRegistry.find("orynx.memory.index.outbox.oldest_pending_age_seconds").gauge().value())
                .isGreaterThanOrEqualTo(119.0);

        // 3. Authorized replay refreshes dead_letter & pending gauges.
        props.setEnabled(true);
        com.orynx.memory.security.MemoryUserContext.set(7L, "jwt");
        try {
            when(verifier.resolveAuthorizedOrgRefId(7L, "org-100", 100L, "jwt")).thenReturn(100L);
            when(outboxRepo.replayDeadLetter(eq(55L), eq(7L), eq(100L), anyLong())).thenReturn(1);
            when(outboxRepo.countByStatus("PENDING")).thenReturn(2L);
            when(outboxRepo.countByStatus("DEAD_LETTER")).thenReturn(1L);
            assertThat(svc.replayDeadLetterForCurrentUser(55L, "org-100", 100L)).isTrue();
            assertThat(promRegistry.find("orynx.memory.index.outbox.pending").gauge().value()).isEqualTo(2.0);
            assertThat(promRegistry.find("orynx.memory.index.outbox.dead_letter").gauge().value()).isEqualTo(1.0);
        } finally {
            com.orynx.memory.security.MemoryUserContext.clear();
        }
    }

    @Test
    void metricLabelSafetyEnforcesFixedBoundedSetsForAuthDenialsAndOperations() {
        PrometheusMeterRegistry promRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MemoryMetrics metrics = new MemoryMetrics(promRegistry);

        metrics.recordSemanticAuthDenial("index");
        metrics.recordSemanticAuthDenial("org-123");
        metrics.recordSemanticAuthDenial("user=7");
        metrics.recordEmbedding("org-secret-op", 1_000_000L, "x".repeat(40));
        metrics.recordQdrant("drop-all", 1_000_000L);
        metrics.recordQdrantError("bad-op", "token=abc");
        metrics.recordIndexOutbox("unknown-out", "user-7");

        String scrape = promRegistry.scrape();
        assertThat(scrape)
                .contains("orynx_memory_semantic_auth_denials_total{operation=\"index\"} 1.0")
                .contains("orynx_memory_semantic_auth_denials_total{operation=\"other\"} 2.0")
                .doesNotContain("org-123")
                .doesNotContain("user=7")
                .doesNotContain("org-secret-op")
                .doesNotContain("drop-all")
                .doesNotContain("token=abc")
                .doesNotContain("unknown-out")
                .doesNotContain("user-7");
    }

    private static void assertBalanced(String expr, char open, char close, String alert) {
        int depth = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == open) depth++;
            else if (c == close) depth--;
            assertThat(depth).as("unbalanced %s%s in %s", open, close, alert).isGreaterThanOrEqualTo(0);
        }
        assertThat(depth).as("unclosed %s%s in %s", open, close, alert).isZero();
    }
}
