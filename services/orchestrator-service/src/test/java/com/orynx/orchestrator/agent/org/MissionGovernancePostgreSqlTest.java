package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.agent.org.persistence.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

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
        "orynx.scheduler.enabled=false",
        "orynx.webhooks.poller.enabled=false",
        "orynx.connectors.poller.enabled=false",
        "orynx.connectors.polling.enabled=false",
        "orynx.http-triggers.redis-fanout.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Testcontainers(disabledWithoutDocker = true)
class MissionGovernancePostgreSqlTest {

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    @org.junit.jupiter.api.BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) TimeZone.setDefault(previousTimeZone);
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_mission_gov_test")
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

    @Autowired private MissionLifecycleService lifecycleService;
    @Autowired private MissionEntityRepository missionRepo;
    @Autowired private MissionPlanVersionRepository versionRepo;
    @Autowired private MissionApprovalRepository approvalRepo;
    @Autowired private MissionAuditEventRepository auditRepo;
    @Autowired private WorkflowEventRecorder workflowEventRecorder;
    @Autowired private JdbcTemplate jdbcTemplate;

    @org.springframework.boot.test.mock.mockito.MockBean
    private KafkaProducer kafkaProducer;

    @AfterEach
    void cleanup() {
        auditRepo.deleteAll();
        approvalRepo.deleteAll();
        versionRepo.deleteAll();
        missionRepo.deleteAll();
    }

    private MissionOrganizationPlan samplePlan(String missionId, boolean approvalRequired, String agentKey) {
        return new MissionOrganizationPlan(
                missionId, "Deploy service", "STANDARD",
                List.of(DepartmentType.OPERATIONS, DepartmentType.ENGINEERING),
                List.of(),
                List.of(new MissionTaskNode(
                        "t1", "Build", DepartmentType.ENGINEERING, agentKey, List.of(), 0,
                        approvalRequired, approvalRequired ? ApprovalCategory.PRODUCTION_DEPLOYMENT : null,
                        List.of("checks_passed"), 2, true, null
                )),
                List.of(),
                approvalRequired ? List.of("t1:PRODUCTION_DEPLOYMENT") : List.of(),
                List.of("All checks passed"), 1, 6, Map.of()
        );
    }

    @Test
    void flywayV22AppliedWithConstraintsAndCascadeDelete() {
        String latest = jdbcTemplate.queryForObject(
                "SELECT version FROM flyway_schema_history_orchestrator WHERE success = true ORDER BY installed_rank DESC LIMIT 1",
                String.class
        );
        assertThat(Integer.parseInt(Objects.requireNonNull(latest))).isGreaterThanOrEqualTo(22);

        // Invalid lifecycle state rejected by PostgreSQL CHECK constraint chk_missions_state
        long now = System.currentTimeMillis();
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO missions (mission_id, user_id, state, current_plan_version, generation, version, created_at, updated_at) VALUES (?, ?, ?, 0, 1, 0, ?, ?)",
                "bad-state", 10L, "BOGUS", now, now
        )).isInstanceOf(DataAccessException.class);

        // Verify ON DELETE CASCADE removes child versions, approvals, audit rows
        lifecycleService.registerPlannedMission(10L, samplePlan("pg-cascade", true, "eng-1"), null, "c1");
        PlanVersionSnapshot v1 = lifecycleService.listVersions(10L, "pg-cascade").get(0);
        lifecycleService.approvePlan(10L, "pg-cascade", new ApprovePlanRequest(1, v1.planHash(), 600L, "ok", "c2"));

        assertThat(versionRepo.count()).isEqualTo(1);
        assertThat(approvalRepo.count()).isEqualTo(1);
        assertThat(auditRepo.count()).isGreaterThanOrEqualTo(2);

        missionRepo.deleteAll();
        assertThat(versionRepo.count()).isZero();
        assertThat(approvalRepo.count()).isZero();
        assertThat(auditRepo.count()).isZero();
    }

    @Test
    void persistsVersionsApprovalsAuditAndSurvivesServiceRecreation() {
        lifecycleService.registerPlannedMission(10L, samplePlan("pg-dur-1", true, "eng-1"), null, "c1");
        PlanVersionSnapshot v1 = lifecycleService.listVersions(10L, "pg-dur-1").get(0);

        // Duplicate approvePlan is idempotent -> stays 1 approval row in PostgreSQL
        lifecycleService.approvePlan(10L, "pg-dur-1", new ApprovePlanRequest(1, v1.planHash(), 600L, "ok", "c2"));
        lifecycleService.approvePlan(10L, "pg-dur-1", new ApprovePlanRequest(1, v1.planHash(), 600L, "retry", "c2"));
        assertThat(approvalRepo.count()).isEqualTo(1);

        // Revise plan -> creates v2 and revokes v1 MISSION_PLAN approval in PostgreSQL
        lifecycleService.revisePlan(10L, "pg-dur-1", new RevisePlanRequest(
                samplePlan("pg-dur-1", true, "eng-2"), "swap engineer", Set.of(), Set.of(), "c3"
        ));

        // Rollback -> creates v3 from v1
        PlanVersionSnapshot v3 = lifecycleService.rollbackPlan(10L, "pg-dur-1", new RollbackPlanRequest(1, "revert", "c4"));
        assertThat(v3.version()).isEqualTo(3);
        assertThat(v3.rolledBack()).isTrue();

        // Brand-new service instance reading ONLY from real PostgreSQL repositories
        MissionLifecycleService fresh = new MissionLifecycleService(
                missionRepo, versionRepo, approvalRepo, auditRepo, workflowEventRecorder
        );
        assertThat(fresh.getState(10L, "pg-dur-1").currentPlanVersion()).isEqualTo(3);
        assertThat(fresh.getState(10L, "pg-dur-1").state()).isEqualTo(MissionLifecycleState.AWAITING_APPROVAL);
        assertThat(fresh.listVersions(10L, "pg-dur-1")).hasSize(3);
        assertThat(fresh.listVersions(10L, "pg-dur-1").get(0).planHash()).isEqualTo(v1.planHash());
        assertThat(fresh.listAudit(10L, "pg-dur-1").size()).isGreaterThanOrEqualTo(4);
        assertThat(approvalRepo.findAll()).allMatch(a -> Boolean.TRUE.equals(a.getRevoked()));

        // Cross-tenant denied
        assertThatThrownBy(() -> fresh.getState(99L, "pg-dur-1")).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void concurrentPlanRevisionsPreventLostUpdatesAndDuplicateVersions() throws Exception {
        lifecycleService.registerPlannedMission(10L, samplePlan("pg-conc-1", false, "eng-1"), null, "c1");

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final String agent = "eng-r" + i;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        lifecycleService.revisePlan(10L, "pg-conc-1", new RevisePlanRequest(
                                samplePlan("pg-conc-1", false, agent), "concurrent revise " + agent,
                                Set.of(), Set.of(), "cc-" + agent
                        ));
                        successes.incrementAndGet();
                    } catch (Exception ex) {
                        conflicts.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // At least one revision succeeds; no duplicate version_number ever persisted
        assertThat(successes.get()).isGreaterThanOrEqualTo(1);
        List<PlanVersionSnapshot> versions = lifecycleService.listVersions(10L, "pg-conc-1");
        Set<Integer> uniqueNums = new HashSet<>();
        for (PlanVersionSnapshot v : versions) {
            assertThat(uniqueNums.add(v.version())).isTrue();
        }
        assertThat(lifecycleService.getState(10L, "pg-conc-1").currentPlanVersion()).isEqualTo(versions.size());
    }
}
