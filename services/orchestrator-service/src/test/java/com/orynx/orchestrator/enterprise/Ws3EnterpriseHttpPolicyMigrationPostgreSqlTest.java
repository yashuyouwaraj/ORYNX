package com.orynx.orchestrator.enterprise;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Isolated PostgreSQL 17 verification for WS-3G migration V27__add_enterprise_http_policy.sql
 * and concurrent atomic CAS approval consumption (16 threads, exactly 1 winner).
 * Never touches the live database.
 */
@Testcontainers(disabledWithoutDocker = true)
class Ws3EnterpriseHttpPolicyMigrationPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws3_test")
            .withUsername("test")
            .withPassword("test");

    @BeforeAll
    static void beforeAll() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void afterAll() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Test
    void v27PreservesExistingPoliciesAddsDefaultsAndAtomicCasAllowsExactlyOneConcurrentConsumer() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 1. Migrate to V26
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .baselineOnMigrate(true).baselineVersion("0").target("26").load().migrate();

        // 2. Seed org & pre-V27 policy row
        jdbc.update("""
                INSERT INTO enterprise_organizations (org_key, display_name, owner_user_id, status, created_at, updated_at)
                VALUES ('acme', 'Acme', 7, 'ACTIVE', 1000, 1000)
                """);
        Long orgId = jdbc.queryForObject("SELECT id FROM enterprise_organizations WHERE org_key = 'acme'", Long.class);
        jdbc.update("""
                INSERT INTO enterprise_policies (org_ref_id, allowed_providers_json, allowed_models_json,
                    max_context_tokens, daily_token_budget, require_approval_external_comms,
                    require_approval_prod_deploy, version, updated_at)
                VALUES (?, '["nvidia"]', '[]', 32768, 1000000, true, true, 1, 1000)
                """, orgId);

        // 3. Apply V27
        var res = Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .table("flyway_schema_history_orchestrator")
                .validateOnMigrate(true).load().migrate();
        assertThat(res.migrationsExecuted).isEqualTo(1);
        assertThat(res.targetSchemaVersion).isEqualTo("27");

        Map<String, Object> pol = jdbc.queryForMap("SELECT * FROM enterprise_policies WHERE org_ref_id = ?", orgId);
        assertThat(pol.get("http_allowed_domains_json")).isEqualTo("[]");
        assertThat(pol.get("http_blocked_domains_json")).isEqualTo("[]");
        assertThat(pol.get("http_allowed_ports_json")).isEqualTo("[443]");
        assertThat(pol.get("http_require_approval_mutating")).isEqualTo(true);
        assertThat(pol.get("http_approval_exempt_domains_json")).isEqualTo("[]");
        assertThat(((Number) pol.get("version")).longValue()).isEqualTo(1L);

        // 4. Real PostgreSQL 17 concurrent CAS consumption (16 threads -> exactly 1 winner)
        jdbc.update("""
                INSERT INTO workflows (name, status, user_id)
                VALUES ('ws3-wf', 'PAUSED', 7)
                """);
        Long wfId = jdbc.queryForObject("SELECT id FROM workflows WHERE name = 'ws3-wf'", Long.class);
        jdbc.update("""
                INSERT INTO workflow_executions (workflow_id, status, started_at, execution_generation)
                VALUES (?, 'PAUSED', 1000, 1)
                """, wfId);
        Long execId = jdbc.queryForObject("SELECT id FROM workflow_executions WHERE workflow_id = ?", Long.class, wfId);
        jdbc.update("""
                INSERT INTO human_waits (user_id, workflow_id, execution_id, task_key, wait_type, prompt,
                    status, decision_payload_json, resume_dispatch_status, version, created_at, updated_at)
                VALUES (7, ?, ?, 'call-1', 'APPROVAL', 'Approve POST', 'APPROVED',
                    '{"approvedOperation":"HTTP_CALL","approvedActionHash":"abc","approvedPolicyVersion":1}',
                    'NOT_REQUIRED', 0, 1000, 1000)
                """, wfId, execId);
        Long waitId = jdbc.queryForObject("SELECT id FROM human_waits WHERE execution_id = ?", Long.class, execId);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch ready = new CountDownLatch(16);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger winners = new AtomicInteger(0);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    int updated = jdbc.update("""
                            UPDATE human_waits
                            SET decision_payload_json = '{"approvedOperation":"HTTP_CALL","consumedAt":2000}',
                                version = version + 1,
                                updated_at = 2000
                            WHERE id = ? AND user_id = 7 AND status = 'APPROVED' AND version = 0
                              AND (decision_payload_json IS NULL OR decision_payload_json NOT LIKE '%"consumedAt"%')
                            """, waitId);
                    if (updated == 1) winners.incrementAndGet();
                    return updated;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (var f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertThat(winners.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // 5. Non-destructive rollback SQL preserves original policy row
        jdbc.execute("""
                ALTER TABLE enterprise_policies
                  DROP COLUMN IF EXISTS http_approval_exempt_domains_json,
                  DROP COLUMN IF EXISTS http_require_approval_mutating,
                  DROP COLUMN IF EXISTS http_allowed_methods_json,
                  DROP COLUMN IF EXISTS http_allowed_ports_json,
                  DROP COLUMN IF EXISTS http_blocked_domains_json,
                  DROP COLUMN IF EXISTS http_allowed_domains_json
                """);
        Map<String, Object> afterRollback = jdbc.queryForMap("SELECT * FROM enterprise_policies WHERE org_ref_id = ?", orgId);
        assertThat(afterRollback.get("allowed_providers_json")).isEqualTo("[\"nvidia\"]");
    }
}
