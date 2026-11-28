package com.orynx.execution;

import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.coordination.ExecutionCoordinationStatus;
import com.orynx.execution.coordination.ExecutionLeaseAcquisitionResult;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.coordination.WorkflowExecutionCoordinationRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 33A: PostgreSQL 17 Testcontainers verification for execution-service
 * cross-topic control-event races: early pause/cancel tombstone upsert,
 * higher-generation lease preemption, and strict asymmetric resume fencing.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_execution",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=false",
        "orynx.legacy-migrations.enabled=false",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ExecutionCoordinationService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step33aExecutionControlFencingPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step33a_exec_fencing")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @BeforeAll
    static void setUtcAndPreMigrateOrchestrator() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + repoRoot.resolve("orchestrator-service/src/main/resources/db/migration"))
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @AfterAll
    static void restoreTz() {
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
    private ExecutionCoordinationService coordinationService;

    @Autowired
    private WorkflowExecutionCoordinationRepository coordinationRepository;

    @BeforeEach
    void clean() {
        coordinationRepository.deleteAll();
    }

    @Test
    void earlyPauseBeforeStartInsertsDurableTombstoneAndBlocksDelayedStart() {
        boolean applied = coordinationService.markPausedFenced(101L, "wf-early-pause", 1L, null);
        assertThat(applied).isTrue();

        WorkflowExecutionCoordination saved = coordinationRepository.findById(101L).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ExecutionCoordinationStatus.PAUSED);
        assertThat(saved.getGeneration()).isEqualTo(1L);

        // Delayed initial workflow-execution (gen 1, isResume=false) MUST be rejected
        ExecutionLeaseAcquisitionResult delayedStart = coordinationService.tryAcquireLease(
                101L, "wf-early-pause", "worker-1", 300, "{}", false, 1L);
        assertThat(delayedStart.isAcquired()).isFalse();
        assertThat(delayedStart.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.PAUSED);
    }

    @Test
    void earlyCancelBeforeStartInsertsDurableTombstoneAndBlocksDelayedStart() {
        boolean applied = coordinationService.markCancelledFenced(102L, "wf-early-cancel", 1L);
        assertThat(applied).isTrue();

        ExecutionLeaseAcquisitionResult delayedStart = coordinationService.tryAcquireLease(
                102L, "wf-early-cancel", "worker-1", 300, "{}", false, 1L);
        assertThat(delayedStart.isAcquired()).isFalse();
        assertThat(delayedStart.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.DUPLICATE_TERMINAL);
    }

    @Test
    void higherGenerationResumePreemptsStaleActiveLeaseAndRejectsDelayedOldPause() {
        // Gen 1 starts and holds an active lease
        ExecutionLeaseAcquisitionResult gen1 = coordinationService.tryAcquireLease(
                103L, "wf-race", "worker-1", 300, "{}", false, 1L);
        assertThat(gen1.isAcquired()).isTrue();
        coordinationService.markRunning(103L, 1L, "worker-1", 300);

        // Gen 2 resume arrives BEFORE gen 1 pause -> MUST preempt active gen 1 lease
        ExecutionLeaseAcquisitionResult gen2 = coordinationService.tryAcquireLease(
                103L, "wf-race", "worker-2", 300, "{}", true, 2L);
        assertThat(gen2.isAcquired()).isTrue();
        assertThat(gen2.getGeneration()).isEqualTo(2L);

        // Delayed gen 1 pause arrives -> MUST be rejected (1 < 2)
        boolean stalePause = coordinationService.markPausedFenced(103L, "wf-race", 1L, null);
        assertThat(stalePause).isFalse();
        assertThat(coordinationRepository.findById(103L).orElseThrow().getStatus())
                .isEqualTo(ExecutionCoordinationStatus.DISPATCHED);
    }

    @Test
    void strictAsymmetricResumeFencingAcceptsHigherGenAndRejectsStaleSameGen() {
        // Gen 1 starts and pauses -> (PAUSED, gen=1)
        coordinationService.tryAcquireLease(104L, "wf-asym", "worker-1", 300, "{}", false, 1L);
        assertThat(coordinationService.markPausedFenced(104L, "wf-asym", 1L, null)).isTrue();

        // Valid gen 2 resume against (PAUSED, gen=1) -> ACCEPTED (2 > 1)
        assertThat(coordinationService.markResumedFenced(104L, 2L)).isTrue();

        // Gen 2 resumes and then pauses -> (PAUSED, gen=2)
        ExecutionLeaseAcquisitionResult gen2 = coordinationService.tryAcquireLease(
                104L, "wf-asym", "worker-1", 300, "{}", true, 2L);
        assertThat(gen2.isAcquired()).isTrue();
        assertThat(coordinationService.markPausedFenced(104L, "wf-asym", 2L, null)).isTrue();

        // Stale duplicate gen 2 resume arriving AFTER gen 2 pause -> REJECTED (2 <= 2)
        assertThat(coordinationService.markResumedFenced(104L, 2L)).isFalse();
    }
}
