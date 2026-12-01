package com.orynx.execution;

import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.TaskSkipReason;
import com.orynx.execution.config.ExecutionSchemaInvariantVerifier;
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

import java.nio.file.Files;
import java.nio.file.Path;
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
 * Step 32: PostgreSQL 17 Testcontainers verification for execution-service Flyway migrations,
 * shared-public multi-service boot (auth + orchestrator + execution), Hibernate ddl-auto=validate
 * including cross-service read-only ExecutionUserSecret, legacy adoption, fail-closed drift,
 * and cross-service concurrent migration safety.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_execution",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ExecutionSchemaInvariantVerifier.class, TaskCheckpointService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step32ExecutionFlywayPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_shared_public")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @BeforeAll
    static void setUtcAndPreMigrateUpstreamServicesInSharedPublic() throws Exception {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        // Run auth-service and orchestrator-service V1 migrations first in the SAME shared `public` schema,
        // mirroring Docker Compose startup ordering (orchestrator owns user_secrets; execution reads it).
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());

        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        Path authMigrationDir = repoRoot.resolve("auth-service/src/main/resources/db/migration");
        Path orchMigrationDir = repoRoot.resolve("orchestrator-service/src/main/resources/db/migration");
        assertThat(Files.isDirectory(authMigrationDir)).isTrue();
        assertThat(Files.isDirectory(orchMigrationDir)).isTrue();

        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_auth")
                .locations("filesystem:" + authMigrationDir)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load()
                .migrate();

        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + orchMigrationDir)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private ExecutionSchemaInvariantVerifier verifier;

    @Autowired
    private TaskCheckpointService checkpointService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void sharedPublicThreeServiceBootPassesHibernateValidateAndCatalogVerifier() {
        // Verify all 3 isolated Flyway history tables succeeded with version 1 in shared public schema
        for (String historyTable : List.of(
                "flyway_schema_history_auth",
                "flyway_schema_history_orchestrator",
                "flyway_schema_history_execution"
        )) {
            Integer ok = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + historyTable + " WHERE version = '1' AND success = true",
                    Integer.class
            );
            assertThat(ok).as("History table %s must have V1 applied", historyTable).isEqualTo(1);
        }

        // Verify catalog invariants (including read-only user_secrets owned by orchestrator)
        verifier.verify();

        // Verify production checkpoint persistence works on Flyway-managed schema
        checkpointService.markTaskTerminal(
                9001L, "t-flyway", "Flyway Task", "NOOP", 1, "[]",
                TaskCheckpointStatus.SKIPPED, 1L, "worker-1", 0, null,
                "Skipped cleanly", TaskSkipReason.BRANCH_SKIPPED
        );
        assertThat(checkpointService.findCheckpoint(9001L, "t-flyway")).isPresent();
    }

    @Test
    void legacyAdoptionAndFailClosedDriftAndCrossServiceConcurrencyOnPostgres17() throws Exception {
        // 1. Legacy adoption: missing skip_reason and missing idx_exec_coord_status_lease with live rows
        JdbcTemplate legacyDb = createIsolatedDb("exec_legacy_adopt");
        legacyDb.execute("""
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
        legacyDb.execute("""
                CREATE TABLE workflow_execution_coordination (
                    workflow_id BIGINT PRIMARY KEY,
                    workflow_name VARCHAR(255),
                    status VARCHAR(32) NOT NULL,
                    acquired_at TIMESTAMPTZ NOT NULL,
                    generation BIGINT NOT NULL DEFAULT 1,
                    recovery_attempts INTEGER NOT NULL DEFAULT 0
                )
                """);
        legacyDb.execute("""
                CREATE TABLE workflow_task_checkpoints (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    workflow_id BIGINT NOT NULL,
                    task_key VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    execution_generation BIGINT NOT NULL,
                    attempt INTEGER NOT NULL DEFAULT 0,
                    updated_at TIMESTAMPTZ NOT NULL
                )
                """);
        legacyDb.execute("INSERT INTO workflow_execution_coordination (workflow_id, workflow_name, status, acquired_at, generation, recovery_attempts) VALUES (55, 'legacy-exec', 'RUNNING', now(), 1, 0)");
        legacyDb.execute("INSERT INTO workflow_task_checkpoints (workflow_id, task_key, status, execution_generation, attempt, updated_at) VALUES (55, 'k1', 'COMPLETED', 1, 1, now())");

        Flyway legacyFw = buildExecutionFlyway(legacyDb);
        legacyFw.migrate();

        assertThat(legacyDb.queryForObject("SELECT workflow_name FROM workflow_execution_coordination WHERE workflow_id = 55", String.class))
                .isEqualTo("legacy-exec");
        ExecutionSchemaInvariantVerifier legacyVerifier = new ExecutionSchemaInvariantVerifier(legacyDb);
        legacyVerifier.verify();

        // 2. Fail-closed drift: drop PK on coordination, drop uk_exec_task_checkpoint, and alter index
        legacyDb.execute("ALTER TABLE workflow_execution_coordination DROP CONSTRAINT workflow_execution_coordination_pkey");
        legacyDb.execute("ALTER TABLE workflow_task_checkpoints DROP CONSTRAINT uk_exec_task_checkpoint");
        legacyDb.execute("DROP INDEX idx_exec_coord_status_lease");
        legacyDb.execute("CREATE INDEX idx_exec_coord_status_lease ON workflow_execution_coordination (workflow_name)");
        assertThatThrownBy(legacyVerifier::verify)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PRIMARY KEY on workflow_execution_coordination")
                .hasMessageContaining("uk_exec_task_checkpoint")
                .hasMessageContaining("idx_exec_coord_status_lease");

        // 3. Fail-closed checksum tamper
        legacyDb.update("UPDATE flyway_schema_history_execution SET checksum = 777777 WHERE version = '1'");
        assertThatThrownBy(legacyFw::validate)
                .isInstanceOf(FlywayValidateException.class);

        // 4. Fail-closed duplicate (workflow_id, task_key) rows in legacy checkpoint table
        JdbcTemplate dupDb = createIsolatedDb("exec_fail_dup");
        dupDb.execute("""
                CREATE TABLE workflow_task_checkpoints (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    workflow_id BIGINT NOT NULL,
                    task_key VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    execution_generation BIGINT NOT NULL,
                    attempt INTEGER NOT NULL DEFAULT 0,
                    updated_at TIMESTAMPTZ NOT NULL
                )
                """);
        dupDb.execute("INSERT INTO workflow_task_checkpoints (workflow_id, task_key, status, execution_generation, attempt, updated_at) VALUES (1, 't1', 'RUNNING', 1, 1, now())");
        dupDb.execute("INSERT INTO workflow_task_checkpoints (workflow_id, task_key, status, execution_generation, attempt, updated_at) VALUES (1, 't1', 'COMPLETED', 1, 1, now())");
        assertThatThrownBy(() -> buildExecutionFlyway(dupDb).migrate())
                .isInstanceOf(FlywayException.class);

        // 5. Cross-service concurrent migrations (auth + orchestrator + execution simultaneously on shared public)
        JdbcTemplate crossDb = createIsolatedDb("cross_service_concurrent");
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch ready = new CountDownLatch(3);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                Flyway f = Flyway.configure().dataSource(crossDb.getDataSource())
                        .table("flyway_schema_history_auth")
                        .locations("filesystem:" + repoRoot.resolve("auth-service/src/main/resources/db/migration"))
                        .baselineOnMigrate(true).baselineVersion("0").validateOnMigrate(true).load();
                ready.countDown();
                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                f.migrate();
                return null;
            }));
            futures.add(pool.submit(() -> {
                Flyway f = Flyway.configure().dataSource(crossDb.getDataSource())
                        .table("flyway_schema_history_orchestrator")
                        .locations("filesystem:" + repoRoot.resolve("orchestrator-service/src/main/resources/db/migration"))
                        .baselineOnMigrate(true).baselineVersion("0").validateOnMigrate(true).load();
                ready.countDown();
                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                f.migrate();
                return null;
            }));
            futures.add(pool.submit(() -> {
                Flyway f = buildExecutionFlyway(crossDb);
                ready.countDown();
                assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
                f.migrate();
                return null;
            }));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Void> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
            new ExecutionSchemaInvariantVerifier(crossDb).verify();
        } finally {
            pool.shutdownNow();
        }
    }

    private JdbcTemplate createIsolatedDb(String dbName) {
        jdbcTemplate.execute("CREATE DATABASE " + dbName);
        String url = POSTGRES.getJdbcUrl().replace("orynx_shared_public", dbName);
        return new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private Flyway buildExecutionFlyway(JdbcTemplate targetJdbc) {
        return Flyway.configure()
                .dataSource(targetJdbc.getDataSource())
                .table("flyway_schema_history_execution")
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load();
    }
}
