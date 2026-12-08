package com.orynx.orchestrator;

import com.orynx.orchestrator.common.config.OrchestratorSchemaInvariantVerifier;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 32: PostgreSQL 17 Testcontainers verification for orchestrator-service Flyway migrations,
 * Hibernate ddl-auto=validate parity, legacy schema adoption with live data preservation,
 * fail-closed drift/constraint/checksum checks, and concurrent migration locking.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(OrchestratorSchemaInvariantVerifier.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step32OrchestratorFlywayPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZone() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_flyway")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private OrchestratorSchemaInvariantVerifier verifier;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void freshMigrationPassesHibernateValidateAndCatalogVerifier() {
        Integer historyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history_orchestrator WHERE version = '1' AND success = true",
                Integer.class
        );
        assertThat(historyCount).isEqualTo(1);

        verifier.verify();

        Workflow wf = workflowRepository.saveAndFlush(Workflow.builder()
                .name("flyway-wf")
                .goal("Verify Flyway + Hibernate validate")
                .status(WorkflowStatus.CREATED)
                .userId(10L)
                .build());
        WorkflowTask task = workflowTaskRepository.saveAndFlush(WorkflowTask.builder()
                .taskKey("step1")
                .name("Step 1")
                .taskType("NOOP")
                .status(TaskStatus.SKIPPED)
                .executionOrder(1)
                .whenJson("{\"left\":1,\"operator\":\"EQ\",\"right\":2}")
                .joinPolicy("ANY_SUCCESS")
                .retryPolicyJson("{\"initialBackoffMs\":500}")
                .workflow(wf)
                .build());
        assertThat(task.getId()).isNotNull();
        assertThat(task.getPriority()).isEqualTo("NORMAL");

        Integer v14Count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history_orchestrator WHERE version = '14' AND success = true",
                Integer.class
        );
        assertThat(v14Count).isEqualTo(1);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO workflow_tasks (name, status, execution_order, workflow_id, priority) VALUES (?, ?, ?, ?, ?)",
                "bad-priority-task", "PENDING", 2, wf.getId(), "URGENT"
        )).isInstanceOf(Exception.class);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO workflow_execution_tasks (execution_id, workflow_id, task_key, name, status, execution_order, priority) VALUES (?, ?, ?, ?, ?, ?, ?)",
                999L, wf.getId(), "bad-key", "Bad", "PENDING", 1, "URGENT"
        )).isInstanceOf(Exception.class);
    }

    @Test
    void legacyAdoptionConvergesColumnsConstraintsIndexesAndPreservesLiveRows() {
        JdbcTemplate legacyJdbc = createIsolatedDb("orch_legacy_adopt");

        // Legacy pre-Step30 schema: missing user_id, missing when_json/join_policy/retry_policy_json,
        // outdated workflows_status_check (no PAUSED/CANCELLED) and workflow_tasks_status_check (no SKIPPED/CANCELLED)
        legacyJdbc.execute("""
                CREATE TABLE workflows (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    name VARCHAR(255),
                    goal VARCHAR(255),
                    status VARCHAR(255) CONSTRAINT workflows_status_check CHECK (status IN ('CREATED', 'RUNNING', 'COMPLETED', 'FAILED'))
                )
                """);
        legacyJdbc.execute("""
                CREATE TABLE workflow_tasks (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    name VARCHAR(255),
                    status VARCHAR(255) CONSTRAINT workflow_tasks_status_check CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
                    execution_order INTEGER,
                    workflow_id BIGINT REFERENCES workflows(id)
                )
                """);
        legacyJdbc.update("INSERT INTO workflows (name, goal, status) VALUES (?, ?, ?)", "legacy-wf", "keep-me", "RUNNING");
        Long wfId = legacyJdbc.queryForObject("SELECT id FROM workflows WHERE name = 'legacy-wf'", Long.class);
        legacyJdbc.update("INSERT INTO workflow_tasks (name, status, execution_order, workflow_id) VALUES (?, ?, ?, ?)",
                "legacy-task", "COMPLETED", 1, wfId);

        Flyway flyway = buildFlyway(legacyJdbc);
        flyway.migrate();

        // Live rows preserved
        assertThat(legacyJdbc.queryForObject("SELECT goal FROM workflows WHERE id = ?", String.class, wfId))
                .isEqualTo("keep-me");
        assertThat(legacyJdbc.queryForObject("SELECT COUNT(*) FROM workflow_tasks WHERE workflow_id = ?", Integer.class, wfId))
                .isEqualTo(1);

        // Updated CHECK constraints accept PAUSED/CANCELLED and SKIPPED
        legacyJdbc.update("UPDATE workflows SET status = 'PAUSED' WHERE id = ?", wfId);
        legacyJdbc.update("UPDATE workflow_tasks SET status = 'SKIPPED' WHERE workflow_id = ?", wfId);
        assertThat(legacyJdbc.queryForObject("SELECT priority FROM workflow_tasks WHERE workflow_id = ?", String.class, wfId))
                .isEqualTo("NORMAL");
        legacyJdbc.update("UPDATE workflow_tasks SET priority = 'CRITICAL' WHERE workflow_id = ?", wfId);
        assertThatThrownBy(() -> legacyJdbc.update("UPDATE workflow_tasks SET priority = 'URGENT' WHERE workflow_id = ?", wfId))
                .isInstanceOf(Exception.class);

        // Catalog verifier passes on converged legacy schema
        new OrchestratorSchemaInvariantVerifier(legacyJdbc).verify();
    }

    @Test
    void failsClosedOnDuplicateSecretsInvalidStatusDriftedConstraintsAndTamperedChecksum() {
        // 1. Duplicate (user_id, secret_key) rows -> V1 fails closed on uk_user_secrets_user_key
        JdbcTemplate dupDb = createIsolatedDb("orch_fail_dup");
        dupDb.execute("""
                CREATE TABLE user_secrets (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    secret_key VARCHAR(64) NOT NULL,
                    encrypted_value TEXT NOT NULL,
                    iv VARCHAR(64) NOT NULL,
                    key_version INTEGER NOT NULL DEFAULT 1,
                    created_at TIMESTAMPTZ NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL
                )
                """);
        dupDb.execute("INSERT INTO user_secrets (user_id, secret_key, encrypted_value, iv, key_version, created_at, updated_at) VALUES (1, 'API_KEY', 'c1', 'iv1', 1, now(), now())");
        dupDb.execute("INSERT INTO user_secrets (user_id, secret_key, encrypted_value, iv, key_version, created_at, updated_at) VALUES (1, 'API_KEY', 'c2', 'iv2', 1, now(), now())");
        assertThatThrownBy(() -> buildFlyway(dupDb).migrate())
                .isInstanceOf(FlywayException.class);

        // 2. Invalid workflows.status row -> V1 fails closed on workflows_status_check
        JdbcTemplate badStatusDb = createIsolatedDb("orch_fail_status");
        badStatusDb.execute("CREATE TABLE workflows (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(255), status VARCHAR(255))");
        badStatusDb.execute("INSERT INTO workflows (name, status) VALUES ('bad', 'CORRUPTED_STATE')");
        assertThatThrownBy(() -> buildFlyway(badStatusDb).migrate())
                .isInstanceOf(FlywayException.class);

        // 3. Drifted constraint + missing NOT NULL + missing FK + checksum tamper
        JdbcTemplate driftDb = createIsolatedDb("orch_fail_drift");
        Flyway driftFlyway = buildFlyway(driftDb);
        driftFlyway.migrate();
        OrchestratorSchemaInvariantVerifier driftVerifier = new OrchestratorSchemaInvariantVerifier(driftDb);
        driftVerifier.verify();

        // Drift: drop NOT NULL, replace unique constraint, drop FK, and inject unexpected CHECK enum literal
        driftDb.execute("ALTER TABLE user_secrets ALTER COLUMN encrypted_value DROP NOT NULL");
        driftDb.execute("ALTER TABLE user_secrets DROP CONSTRAINT uk_user_secrets_user_key");
        driftDb.execute("ALTER TABLE user_secrets ADD CONSTRAINT uk_user_secrets_user_key UNIQUE (secret_key)");
        driftDb.execute("ALTER TABLE workflow_tasks DROP CONSTRAINT fk_workflow_tasks_workflow");
        driftDb.execute("ALTER TABLE workflows DROP CONSTRAINT workflows_status_check");
        driftDb.execute("ALTER TABLE workflows ADD CONSTRAINT workflows_status_check CHECK (status IN ('CREATED', 'RUNNING', 'PAUSED', 'COMPLETED', 'FAILED', 'CANCELLED', 'ROGUE_STATUS'))");
        assertThatThrownBy(driftVerifier::verify)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("uk_user_secrets_user_key")
                .hasMessageContaining("encrypted_value")
                .hasMessageContaining("Missing foreign key on workflow_tasks.workflow_id")
                .hasMessageContaining("unexpected value(s)")
                .hasMessageContaining("ROGUE_STATUS");

        // 4. Wrong column type -> Hibernate ddl-auto=validate fails closed with SchemaManagementException
        JdbcTemplate wrongTypeDb = createIsolatedDb("orch_wrong_type");
        buildFlyway(wrongTypeDb).migrate();
        wrongTypeDb.execute("ALTER TABLE workflows ALTER COLUMN name TYPE INTEGER USING 0");
        org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean emf =
                new org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(wrongTypeDb.getDataSource());
        emf.setPackagesToScan("com.orynx.orchestrator.workflow", "com.orynx.orchestrator.execution", "com.orynx.orchestrator.secrets");
        emf.setJpaVendorAdapter(new org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter());
        java.util.Properties jpaProps = new java.util.Properties();
        jpaProps.setProperty("hibernate.hbm2ddl.auto", "validate");
        jpaProps.setProperty("hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy");
        emf.setJpaProperties(jpaProps);
        assertThatThrownBy(emf::afterPropertiesSet)
                .rootCause()
                .isInstanceOf(org.hibernate.tool.schema.spi.SchemaManagementException.class)
                .hasMessageContaining("wrong column type")
                .hasMessageContaining("name");

        // Checksum tamper
        driftDb.update("UPDATE flyway_schema_history_orchestrator SET checksum = -12345 WHERE version = '1'");
        assertThatThrownBy(driftFlyway::validate)
                .isInstanceOf(FlywayValidateException.class);
    }

    @Test
    void concurrentSameServiceFlywayMigrationsSerializeCleanly() throws Exception {
        JdbcTemplate concDb = createIsolatedDb("orch_concurrent");
        int threads = 3;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    Flyway fw = buildFlyway(concDb);
                    ready.countDown();
                    assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                    fw.migrate();
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            Integer applied = concDb.queryForObject(
                    "SELECT COUNT(*) FROM flyway_schema_history_orchestrator WHERE version = '1' AND success = true",
                    Integer.class
            );
            assertThat(applied).isEqualTo(1);
            new OrchestratorSchemaInvariantVerifier(concDb).verify();
        } finally {
            pool.shutdownNow();
        }
    }

    private JdbcTemplate createIsolatedDb(String dbName) {
        jdbcTemplate.execute("CREATE DATABASE " + dbName);
        String url = POSTGRES.getJdbcUrl().replace("orynx_orch_flyway", dbName);
        return new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private Flyway buildFlyway(JdbcTemplate targetJdbc) {
        return Flyway.configure()
                .dataSource(targetJdbc.getDataSource())
                .table("flyway_schema_history_orchestrator")
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load();
    }
}
