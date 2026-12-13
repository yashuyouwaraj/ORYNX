package com.orynx.orchestrator.common.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.flyway.enabled=false", // We'll run Flyway manually
        "orynx.schema.verify-invariants=false",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class M0MigrationPostgreSqlTest {

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_m0_migration")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        String publicPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(RSA_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> publicPem);
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Flyway flyway;

    @BeforeAll
    static void setup() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void teardown() {
        POSTGRES.stop();
    }

    @Test
    void migrateFromV17ToLatest_V18ColumnsConstraintsIndexesExistAndDataPreserved() {
        // Run Flyway to V17 first
        flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("db/migration")
                .table("flyway_schema_history_orchestrator")
                .target("17")
                .load();
        flyway.migrate();

        // Insert representative rows in V17 schema
        // Minimal parent workflows to satisfy FK constraints
        long wf1 = jdbcTemplate.queryForObject("""
                INSERT INTO workflows (name, status, user_id) VALUES ('M0 migration wf1', 'CREATED', 1)
                RETURNING id
                """, Long.class);
        long wf2 = jdbcTemplate.queryForObject("""
                INSERT INTO workflows (name, status, user_id) VALUES ('M0 migration wf2', 'CREATED', 1)
                RETURNING id
                """, Long.class);

        // Webhook trigger and delivery
        long triggerId = jdbcTemplate.queryForObject("""
                INSERT INTO webhook_triggers (user_id, workflow_id, trigger_key, name, event_type, enabled, encrypted_secret, secret_iv, secret_key_version, replay_window_seconds, created_at, updated_at)
                VALUES (1, %d, 'test-key', 'Test Trigger', 'test.event', true, 'secret', 'iv', 1, 300, 1000, 1000)
                RETURNING id
                """.formatted(wf1), Long.class);

        long deliveryId = jdbcTemplate.queryForObject("""
                INSERT INTO webhook_deliveries (trigger_id, delivery_id, event_type, request_timestamp, status, execution_id, failure_reason, received_at)
                VALUES (?, 'del-old-1', 'test.event', 1000, 'ACCEPTED', NULL, NULL, 1000)
                RETURNING id
                """, Long.class, triggerId);

        // Schedule execution
        long scheduleId = jdbcTemplate.queryForObject("""
                INSERT INTO workflow_schedules (workflow_id, user_id, name, schedule_type, cron_expression, timezone, enabled, paused, version_policy, missed_fire_policy, concurrency_policy, schedule_generation, version, created_at, updated_at, next_fire_at)
                VALUES (%d, 1, 'Test Schedule', 'CRON', '* * * * *', 'UTC', true, false, 'CURRENT_VERSION_AT_FIRE_TIME', 'SKIP', 'ALLOW', 1, 0, 1000, 1000, 2000)
                RETURNING id
                """.formatted(wf1), Long.class);

        long schedExecId = jdbcTemplate.queryForObject("""
                INSERT INTO schedule_executions (schedule_id, workflow_id, execution_id, resolved_version_id, resolved_version_number, scheduled_fire_at, logical_dispatch_key, schedule_generation, dispatch_status, actual_dispatch_at, scheduler_lateness_ms, missed_fire_handled, failure_reason, claim_instance_id, created_at)
                VALUES (?, %d, NULL, NULL, NULL, 2000, ?, 1, 'CLAIMED', 2000, 0, false, NULL, 'instance-1', 2000)
                RETURNING id
                """.formatted(wf1), Long.class, scheduleId, scheduleId + ":2000");

        // Form trigger and submission
        long formTriggerId = jdbcTemplate.queryForObject("""
                INSERT INTO form_triggers (user_id, workflow_id, form_key, name, description, fields_json, enabled, created_at, updated_at)
                VALUES (1, %d, 'test-form', 'Test Form', 'Desc', '{}', true, 1000, 1000)
                RETURNING id
                """.formatted(wf1), Long.class);

        long formSubmissionId = jdbcTemplate.queryForObject("""
                INSERT INTO form_submissions (form_trigger_id, submission_key, payload_json, status, attempt_count, max_attempts, next_attempt_at, submitted_at, updated_at)
                VALUES (?, 'sub-old-1', '{}', 'PENDING', 0, 5, NOW(), 1000, NOW())
                RETURNING id
                """, Long.class, formTriggerId);

        // Workflow chain dispatch
        long parentExecId = jdbcTemplate.queryForObject("""
                INSERT INTO workflow_executions (workflow_id, status, started_at, completed_at, execution_generation, version_number, input_json, user_id, idempotency_key, parent_execution_id, trigger_source, chain_depth)
                VALUES (%d, 'COMPLETED', 1000, 2000, 1, 1, '{}', 1, 'parent-key', NULL, NULL, 0)
                RETURNING id
                """.formatted(wf1), Long.class);

        long chainDispatchId = jdbcTemplate.queryForObject("""
                INSERT INTO workflow_chain_dispatches (parent_workflow_id, parent_execution_id, child_workflow_id, user_id, idempotency_key, parent_version_number, parent_completed_at, chain_depth, status, attempt_count, max_attempts, next_attempt_at, last_error, created_at, updated_at)
                VALUES (%d, ?, %d, 1, 'chain-key-1', 1, 2000, 1, 'PENDING', 0, 5, NOW(), NULL, NOW(), NOW())
                RETURNING id
                """.formatted(wf1, wf2), Long.class, parentExecId);

        // Now migrate to latest (includes V18)
        flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("db/migration")
                .table("flyway_schema_history_orchestrator")
                .load();
        flyway.migrate();

        // Verify V18 columns exist on webhook_deliveries
        assertColumnExists("webhook_deliveries", "payload_json");
        assertColumnExists("webhook_deliveries", "attempt_count");
        assertColumnExists("webhook_deliveries", "max_attempts");
        assertColumnExists("webhook_deliveries", "next_attempt_at");
        assertColumnExists("webhook_deliveries", "locked_by");
        assertColumnExists("webhook_deliveries", "locked_until");
        assertColumnExists("webhook_deliveries", "dispatched_at");
        assertColumnExists("webhook_deliveries", "updated_at");

        // Verify V18 columns exist on schedule_executions
        assertColumnExists("schedule_executions", "dispatch_lease_until");
        assertColumnExists("schedule_executions", "dispatch_claim_token");
        assertColumnExists("schedule_executions", "attempt_count");
        assertColumnExists("schedule_executions", "max_attempts");

        // Verify CHECK constraint updated on webhook_deliveries includes CLAIMED
        String checkDef = jdbcTemplate.queryForObject("""
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                WHERE t.relname = 'webhook_deliveries' AND c.conname = 'chk_webhook_delivery_status'
                """, String.class);
        assertThat(checkDef).contains("CLAIMED");

        // Verify CHECK constraint on webhook_deliveries attempts
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                WHERE t.relname = 'webhook_deliveries' AND c.conname = 'chk_webhook_delivery_attempts'
                """, Integer.class);
        assertThat(count).isEqualTo(1);

        // Verify CHECK constraint on schedule_executions attempts
        count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_constraint c
                JOIN pg_class t ON c.conrelid = t.oid
                WHERE t.relname = 'schedule_executions' AND c.conname = 'chk_sched_exec_attempts'
                """, Integer.class);
        assertThat(count).isEqualTo(1);

        // Verify partial index idx_webhook_deliveries_active_poll
        count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_index ix
                JOIN pg_class i ON i.oid = ix.indexrelid
                JOIN pg_class t ON t.oid = ix.indrelid
                WHERE t.relname = 'webhook_deliveries' AND i.relname = 'idx_webhook_deliveries_active_poll'
                AND ix.indpred IS NOT NULL
                """, Integer.class);
        assertThat(count).isEqualTo(1);

        // Verify partial index idx_sched_exec_lease
        count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM pg_index ix
                JOIN pg_class i ON i.oid = ix.indexrelid
                JOIN pg_class t ON t.oid = ix.indrelid
                WHERE t.relname = 'schedule_executions' AND i.relname = 'idx_sched_exec_lease'
                AND ix.indpred IS NOT NULL
                """, Integer.class);
        assertThat(count).isEqualTo(1);

        // Verify data preserved
        // Webhook delivery row still exists with original data
        String status = jdbcTemplate.queryForObject("SELECT status FROM webhook_deliveries WHERE id = ?", String.class, deliveryId);
        assertThat(status).isEqualTo("ACCEPTED");

        String deliveryIdVal = jdbcTemplate.queryForObject("SELECT delivery_id FROM webhook_deliveries WHERE id = ?", String.class, deliveryId);
        assertThat(deliveryIdVal).isEqualTo("del-old-1");

        // Schedule execution row preserved
        String dispatchStatus = jdbcTemplate.queryForObject("SELECT dispatch_status FROM schedule_executions WHERE id = ?", String.class, schedExecId);
        assertThat(dispatchStatus).isEqualTo("CLAIMED");

        // Form submission preserved
        String formStatus = jdbcTemplate.queryForObject("SELECT status FROM form_submissions WHERE id = ?", String.class, formSubmissionId);
        assertThat(formStatus).isEqualTo("PENDING");

        // Chain dispatch preserved
        String chainStatus = jdbcTemplate.queryForObject("SELECT status FROM workflow_chain_dispatches WHERE id = ?", String.class, chainDispatchId);
        assertThat(chainStatus).isEqualTo("PENDING");

        // Verify new columns have default values for existing rows
        // Pre-V18 rows keep payload_json NULL (payload was never stored pre-M0; recovery
        // dispatches such legacy rows with an empty provider payload — see report §14).
        Object legacyPayload = jdbcTemplate.queryForObject("SELECT payload_json FROM webhook_deliveries WHERE id = ?", Object.class, deliveryId);
        assertThat(legacyPayload).isNull();

        // Pre-V18 CLAIMED rows keep dispatch_lease_until NULL, which recovery treats as expired.
        Object legacyLease = jdbcTemplate.queryForObject("SELECT dispatch_lease_until FROM schedule_executions WHERE id = ?", Object.class, schedExecId);
        assertThat(legacyLease).isNull();
        Integer attemptCount = jdbcTemplate.queryForObject("SELECT attempt_count FROM webhook_deliveries WHERE id = ?", Integer.class, deliveryId);
        assertThat(attemptCount).isEqualTo(0);

        Integer maxAttempts = jdbcTemplate.queryForObject("SELECT max_attempts FROM webhook_deliveries WHERE id = ?", Integer.class, deliveryId);
        assertThat(maxAttempts).isEqualTo(5);

        Object nextAttemptAt = jdbcTemplate.queryForObject("SELECT next_attempt_at FROM webhook_deliveries WHERE id = ?", Object.class, deliveryId);
        assertThat(nextAttemptAt).isNotNull();

        Object updatedAt = jdbcTemplate.queryForObject("SELECT updated_at FROM webhook_deliveries WHERE id = ?", Object.class, deliveryId);
        assertThat(updatedAt).isNotNull();

        Integer schedAttemptCount = jdbcTemplate.queryForObject("SELECT attempt_count FROM schedule_executions WHERE id = ?", Integer.class, schedExecId);
        assertThat(schedAttemptCount).isEqualTo(0);

        Integer schedMaxAttempts = jdbcTemplate.queryForObject("SELECT max_attempts FROM schedule_executions WHERE id = ?", Integer.class, schedExecId);
        assertThat(schedMaxAttempts).isEqualTo(5);
    }

    private void assertColumnExists(String table, String column) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """, Integer.class, table, column);
        assertThat(count).isEqualTo(1);
    }
}