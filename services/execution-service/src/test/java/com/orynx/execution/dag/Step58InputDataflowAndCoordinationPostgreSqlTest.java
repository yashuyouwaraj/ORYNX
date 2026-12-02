package com.orynx.execution.dag;

import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.config.ExecutionSchemaInvariantVerifier;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Step 58: PostgreSQL 17 Testcontainers verification for:
 * - V4 migration + ExecutionSchemaInvariantVerifier
 * - Concurrent ExecutionCoordinationService leases for the same workflowId under distinct executionIds
 * - Isolated TaskCheckpointService checkpoints per executionId
 * - DagDataflowResolver & DagConditionEvaluator {{input.<path>}} resolution and secret non-re-scanning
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
@Import({
        ExecutionSchemaInvariantVerifier.class,
        ExecutionCoordinationService.class,
        TaskCheckpointService.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step58InputDataflowAndCoordinationPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step58_exec")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @BeforeAll
    static void setUtcAndPreMigrateUpstreamServices() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();

        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_auth")
                .locations("filesystem:" + repoRoot.resolve("auth-service/src/main/resources/db/migration"))
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
                .load()
                .migrate();

        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + repoRoot.resolve("orchestrator-service/src/main/resources/db/migration"))
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .validateOnMigrate(true)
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
    private ExecutionSchemaInvariantVerifier invariantVerifier;

    @Autowired
    private ExecutionCoordinationService coordinationService;

    @Autowired
    private WorkflowExecutionCoordinationRepository coordinationRepository;

    @Autowired
    private TaskCheckpointService checkpointService;

    @Autowired
    private WorkflowTaskCheckpointRepository checkpointRepository;

    @BeforeEach
    void cleanTables() {
        checkpointRepository.deleteAll();
        coordinationRepository.deleteAll();
    }

    @Test
    void schemaInvariantVerifierPassesAfterV4Migration() {
        invariantVerifier.verify();
    }

    @Test
    void concurrentExecutionsOfSameWorkflowHoldIndependentLeasesAndCheckpoints() {
        long sharedWorkflowId = 500L;
        long exec1 = 1001L;
        long exec2 = 1002L;

        ExecutionLeaseAcquisitionResult lease1 = coordinationService.tryAcquireLease(
                exec1, sharedWorkflowId, "concurrent-wf", "worker-a", 60L,
                "{\"tasks\":[]}", "{\"region\":\"us-east-1\"}",
                false, null, 10L, 1, false
        );
        ExecutionLeaseAcquisitionResult lease2 = coordinationService.tryAcquireLease(
                exec2, sharedWorkflowId, "concurrent-wf", "worker-b", 60L,
                "{\"tasks\":[]}", "{\"region\":\"eu-west-1\"}",
                false, null, 10L, 1, false
        );

        assertThat(lease1.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.ACQUIRED);
        assertThat(lease2.getStatus()).isEqualTo(ExecutionLeaseAcquisitionResult.Status.ACQUIRED);

        WorkflowExecutionCoordination coord1 = coordinationRepository.findById(exec1).orElseThrow();
        WorkflowExecutionCoordination coord2 = coordinationRepository.findById(exec2).orElseThrow();
        assertThat(coord1.getWorkflowId()).isEqualTo(sharedWorkflowId);
        assertThat(coord2.getWorkflowId()).isEqualTo(sharedWorkflowId);
        assertThat(coord1.getStatus()).isEqualTo(ExecutionCoordinationStatus.DISPATCHED);
        assertThat(coord2.getStatus()).isEqualTo(ExecutionCoordinationStatus.DISPATCHED);
        assertThat(coord1.getInputJson()).contains("us-east-1");
        assertThat(coord2.getInputJson()).contains("eu-west-1");

        // Isolated checkpoints for the same taskKey across concurrent executions
        boolean started1 = checkpointService.markTaskRunning(
                exec1, "fetch_region", "Fetch Region", "HTTP_CALL", 0, "[]",
                lease1.getGeneration(), "worker-a", 1
        );
        boolean started2 = checkpointService.markTaskRunning(
                exec2, "fetch_region", "Fetch Region", "HTTP_CALL", 0, "[]",
                lease2.getGeneration(), "worker-b", 1
        );
        assertThat(started1).isTrue();
        assertThat(started2).isTrue();

        checkpointService.markTaskTerminal(
                exec1, "fetch_region", "Fetch Region", "HTTP_CALL", 0, "[]",
                TaskCheckpointStatus.COMPLETED, lease1.getGeneration(), "worker-a", 1,
                "{\"region\":\"us-east-1\"}", null
        );
        checkpointService.markTaskTerminal(
                exec2, "fetch_region", "Fetch Region", "HTTP_CALL", 0, "[]",
                TaskCheckpointStatus.FAILED, lease2.getGeneration(), "worker-b", 1,
                null, "timeout in eu-west-1"
        );

        Map<String, WorkflowTaskCheckpoint> cp1 = checkpointService.loadCheckpointsByTaskKey(exec1);
        Map<String, WorkflowTaskCheckpoint> cp2 = checkpointService.loadCheckpointsByTaskKey(exec2);

        assertThat(cp1).containsKey("fetch_region");
        assertThat(cp2).containsKey("fetch_region");
        assertThat(cp1.get("fetch_region").getStatus()).isEqualTo(TaskCheckpointStatus.COMPLETED);
        assertThat(cp1.get("fetch_region").getOutputJson()).contains("us-east-1");
        assertThat(cp2.get("fetch_region").getStatus()).isEqualTo(TaskCheckpointStatus.FAILED);
        assertThat(cp2.get("fetch_region").getErrorMessage()).contains("eu-west-1");
    }

    @Test
    void inputDataflowResolvesPathsAndPreventsSecretReScanning() {
        Map<String, Object> executionInput = Map.of(
                "region", "ap-south-1",
                "customer", Map.of("tier", "enterprise", "retries", 3),
                "items", List.of("alpha", "beta"),
                "untrusted", "{{secret:db_password}}"
        );
        Map<String, Map<String, Object>> outputs = Map.of(
                "prev", Map.of("status", "OK")
        );

        Map<String, Object> rawConfig = Map.of(
                "url", "https://api.example.com/{{input.region}}/tier/{{input.customer.tier}}",
                "firstItem", "{{input.items[0]}}",
                "injected", "{{input.untrusted}}",
                "prevStatus", "{{tasks.prev.output.status}}"
        );

        // Using resolveTemplateString directly with a secret lookup to verify secret non-re-scanning
        String resolvedUrl = DagDataflowResolver.resolveTemplateString(
                rawConfig.get("url").toString(), Set.of("prev"), outputs, executionInput,
                key -> "RESOLVED_" + key
        );
        String resolvedInjected = DagDataflowResolver.resolveTemplateString(
                rawConfig.get("injected").toString(), Set.of("prev"), outputs, executionInput,
                key -> "RESOLVED_" + key
        );
        String resolvedSecret = DagDataflowResolver.resolveTemplateString(
                "Bearer {{secret:api_token}}", Set.of("prev"), outputs, executionInput,
                key -> "RESOLVED_" + key
        );

        assertThat(resolvedUrl).isEqualTo("https://api.example.com/ap-south-1/tier/enterprise");
        assertThat(resolvedInjected).isEqualTo("{{secret:db_password}}");
        assertThat(resolvedSecret).isEqualTo("Bearer RESOLVED_api_token");

        Map<String, Object> resolvedConfig = DagDataflowResolver.resolveConfig(
                rawConfig, Set.of("prev"), outputs, executionInput
        );
        assertThat(resolvedConfig.get("firstItem")).isEqualTo("alpha");
        assertThat(resolvedConfig.get("prevStatus")).isEqualTo("OK");

        // DagConditionEvaluator against {{input.*}}
        Map<String, Object> condTrue = Map.of(
                "left", "{{input.customer.tier}}",
                "operator", "EQ",
                "right", "enterprise"
        );
        Map<String, Object> condFalse = Map.of(
                "left", "{{input.customer.retries}}",
                "operator", "GT",
                "right", 5
        );
        assertThat(DagConditionEvaluator.evaluate(condTrue, Set.of("prev"), outputs, executionInput)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(condFalse, Set.of("prev"), outputs, executionInput)).isFalse();
    }

    @Test
    void auditRemediation_outboxSpecUsesExecutionIdAndEscapedBackslashResolvesCorrectly() {
        com.orynx.execution.event.dto.WorkflowCompletedEvent ev1 =
                com.orynx.execution.event.dto.WorkflowCompletedEvent.builder()
                        .workflowId(500L)
                        .executionId(1001L)
                        .workflowName("wf")
                        .success(true)
                        .generation(1L)
                        .eventId("ev-1001")
                        .build();
        com.orynx.execution.outbox.ExecutionOutboxSpec spec =
                com.orynx.execution.outbox.ExecutionOutboxSpec.forWorkflowCompleted(ev1);
        assertThat(spec.aggregateId()).isEqualTo("1001");
        assertThat(spec.partitionKey()).isEqualTo("500");

        // Double backslash before {{ evaluates expression after literal backslash
        String doubleBackslash = DagDataflowResolver.resolveTemplateString(
                "\\\\{{input.region}}", Set.of(), Map.of(), Map.of("region", "us-west-2"), null
        );
        assertThat(doubleBackslash).isEqualTo("\\\\us-west-2");

        // Single backslash escapes {{
        String singleBackslash = DagDataflowResolver.resolveTemplateString(
                "\\{{input.region}}", Set.of(), Map.of(), Map.of("region", "us-west-2"), null
        );
        assertThat(singleBackslash).isEqualTo("{{input.region}}");
    }
}
