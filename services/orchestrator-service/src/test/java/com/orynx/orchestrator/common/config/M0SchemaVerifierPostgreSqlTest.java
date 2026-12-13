package com.orynx.orchestrator.common.config;

import com.orynx.orchestrator.kafka.KafkaProducer;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class M0SchemaVerifierPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_m0_verifier")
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
    private OrchestratorSchemaInvariantVerifier verifier;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    @BeforeAll
    static void setup() {
        // postgres:17 rejects the legacy Asia/Calcutta alias; force a valid JVM timezone before connections are opened.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void teardown() {
        POSTGRES.stop();
    }

    @Test
    void healthySchema_PassesVerification() {
        // Should not throw
        verifier.verify();
    }

    @Test
    void dropUkWorkflowExecutionsWfUserIdemKey_FailsVerification() {
        // Drop the V15 partial unique index
        jdbcTemplate.execute("DROP INDEX IF EXISTS uk_workflow_executions_wf_user_idem_key");

        assertThatThrownBy(() -> verifier.verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Missing partial unique index uk_workflow_executions_wf_user_idem_key");

        // Restore by re-running V15 migration SQL
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uk_workflow_executions_wf_user_idem_key
                    ON workflow_executions (workflow_id, user_id, idempotency_key)
                    WHERE idempotency_key IS NOT NULL AND user_id IS NOT NULL
                """);

        // Should pass again
        verifier.verify();
    }

    @Test
    void dropFormTriggersTable_FailsVerification() {
        // Drop form_triggers table
        jdbcTemplate.execute("DROP TABLE IF EXISTS form_submissions CASCADE");
        jdbcTemplate.execute("DROP TABLE IF EXISTS form_triggers CASCADE");

        assertThatThrownBy(() -> verifier.verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("form_triggers");

        // Restore by re-running V17 migration SQL
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS form_triggers (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    workflow_id BIGINT NOT NULL REFERENCES workflows(id) ON DELETE CASCADE,
                    form_key VARCHAR(64) NOT NULL,
                    name VARCHAR(120) NOT NULL,
                    description VARCHAR(500),
                    fields_json TEXT NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at BIGINT NOT NULL,
                    updated_at BIGINT NOT NULL,
                    CONSTRAINT uk_form_triggers_key UNIQUE (form_key)
                );
                CREATE INDEX IF NOT EXISTS idx_form_triggers_user ON form_triggers (user_id, id DESC);
                CREATE INDEX IF NOT EXISTS idx_form_triggers_workflow ON form_triggers (workflow_id);
                CREATE TABLE IF NOT EXISTS form_submissions (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    form_trigger_id BIGINT NOT NULL REFERENCES form_triggers(id) ON DELETE CASCADE,
                    submission_key VARCHAR(96) NOT NULL,
                    payload_json TEXT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    max_attempts INTEGER NOT NULL DEFAULT 5,
                    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    locked_by VARCHAR(128),
                    locked_until TIMESTAMPTZ,
                    execution_id BIGINT REFERENCES workflow_executions(id) ON DELETE SET NULL,
                    failure_reason VARCHAR(500),
                    submitted_at BIGINT NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    dispatched_at TIMESTAMPTZ,
                    CONSTRAINT uk_form_submissions_idemp UNIQUE (form_trigger_id, submission_key),
                    CONSTRAINT chk_form_submission_status CHECK (status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT', 'DISPATCHED', 'FAILED')),
                    CONSTRAINT chk_form_submission_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)
                );
                CREATE INDEX IF NOT EXISTS idx_form_submissions_trigger_ts ON form_submissions (form_trigger_id, submitted_at DESC, id DESC);
                CREATE INDEX IF NOT EXISTS idx_form_submissions_active_poll ON form_submissions (status, next_attempt_at, id) WHERE status IN ('PENDING', 'RETRY_WAIT', 'CLAIMED');
                """);

        verifier.verify();
    }

    @Test
    void dropFormSubmissionsTable_FailsVerification() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS form_submissions CASCADE");

        assertThatThrownBy(() -> verifier.verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("form_submissions");

        // Restore
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS form_submissions (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    form_trigger_id BIGINT NOT NULL REFERENCES form_triggers(id) ON DELETE CASCADE,
                    submission_key VARCHAR(96) NOT NULL,
                    payload_json TEXT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    max_attempts INTEGER NOT NULL DEFAULT 5,
                    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    locked_by VARCHAR(128),
                    locked_until TIMESTAMPTZ,
                    execution_id BIGINT REFERENCES workflow_executions(id) ON DELETE SET NULL,
                    failure_reason VARCHAR(500),
                    submitted_at BIGINT NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    dispatched_at TIMESTAMPTZ,
                    CONSTRAINT uk_form_submissions_idemp UNIQUE (form_trigger_id, submission_key),
                    CONSTRAINT chk_form_submission_status CHECK (status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT', 'DISPATCHED', 'FAILED')),
                    CONSTRAINT chk_form_submission_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1)
                );
                CREATE INDEX IF NOT EXISTS idx_form_submissions_trigger_ts ON form_submissions (form_trigger_id, submitted_at DESC, id DESC);
                CREATE INDEX IF NOT EXISTS idx_form_submissions_active_poll ON form_submissions (status, next_attempt_at, id) WHERE status IN ('PENDING', 'RETRY_WAIT', 'CLAIMED');
                """);

        verifier.verify();
    }

    @Test
    void dropWorkflowChainDispatchesTable_FailsVerification() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS workflow_chain_dispatches CASCADE");

        assertThatThrownBy(() -> verifier.verify())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("workflow_chain_dispatches");

        // Restore by re-running V16 migration SQL
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS workflow_chain_dispatches (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    parent_workflow_id BIGINT NOT NULL REFERENCES workflows(id) ON DELETE CASCADE,
                    parent_execution_id BIGINT NOT NULL REFERENCES workflow_executions(id) ON DELETE CASCADE,
                    child_workflow_id BIGINT NOT NULL REFERENCES workflows(id) ON DELETE CASCADE,
                    user_id BIGINT NOT NULL,
                    idempotency_key VARCHAR(128) NOT NULL,
                    parent_version_number INTEGER,
                    parent_completed_at BIGINT NOT NULL,
                    chain_depth INTEGER NOT NULL,
                    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    max_attempts INTEGER NOT NULL DEFAULT 5,
                    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    locked_by VARCHAR(128),
                    locked_until TIMESTAMPTZ,
                    child_execution_id BIGINT REFERENCES workflow_executions(id) ON DELETE SET NULL,
                    last_error VARCHAR(512),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                    dispatched_at TIMESTAMPTZ,
                    CONSTRAINT uk_wf_chain_dispatch_parent_child UNIQUE (parent_execution_id, child_workflow_id),
                    CONSTRAINT uk_wf_chain_dispatch_idem_key UNIQUE (idempotency_key),
                    CONSTRAINT chk_wf_chain_dispatch_status CHECK (status IN ('PENDING', 'CLAIMED', 'RETRY_WAIT', 'DISPATCHED', 'FAILED', 'SKIPPED')),
                    CONSTRAINT chk_wf_chain_dispatch_attempts CHECK (attempt_count >= 0 AND max_attempts >= 1),
                    CONSTRAINT chk_wf_chain_dispatch_depth CHECK (chain_depth >= 1)
                );
                CREATE INDEX IF NOT EXISTS idx_wf_chain_dispatch_active_poll ON workflow_chain_dispatches (status, next_attempt_at, id) WHERE status IN ('PENDING', 'RETRY_WAIT', 'CLAIMED');
                """);

        verifier.verify();
    }

    @Test
    void missingV18DurabilityColumn_FailsVerification() {
        assertThatThrownBy(() -> {
            jdbcTemplate.execute("ALTER TABLE webhook_deliveries DROP COLUMN locked_by");
            verifier.verify();
        })
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("locked_by");
        // Restore the column
        jdbcTemplate.execute("ALTER TABLE webhook_deliveries ADD COLUMN locked_by VARCHAR(128)");
        verifier.verify();
    }
}