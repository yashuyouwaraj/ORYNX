package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.org.MissionIntelligenceDtos.*;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.ApprovePlanRequest;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.MissionLifecycleState;
import com.orynx.orchestrator.agent.org.MissionLifecycleDtos.PlanVersionSnapshot;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import java.util.*;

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
class MissionIntelligencePostgreSqlTest {

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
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
            .withDatabaseName("orynx_mission_intel_test")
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

    @Autowired private MissionIntelligenceService intelligenceService;
    @Autowired private MissionLifecycleService lifecycleService;
    @Autowired private MissionOrganizationService organizationService;
    @Autowired private com.orynx.orchestrator.agent.AgentRepository agentRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        jdbcTemplate.execute("DELETE FROM organizational_memory_entries");
        jdbcTemplate.execute("DELETE FROM mission_audit_events");
        jdbcTemplate.execute("DELETE FROM mission_approvals");
        jdbcTemplate.execute("DELETE FROM mission_plan_versions");
        jdbcTemplate.execute("DELETE FROM missions");
        jdbcTemplate.execute("DELETE FROM agents");
    }

    @Test
    void fullAdaptiveMissionLifecyclePreservesGovernanceApprovalsAndLearningInPostgreSql() {
        long now = System.currentTimeMillis();
        agentRepository.saveAndFlush(com.orynx.orchestrator.agent.Agent.builder()
                .userId(10L).agentKey("eng-1").displayName("Eng 1").role("ENGINEER")
                .status(com.orynx.orchestrator.agent.AgentStatus.ACTIVE)
                .allowedCapabilitiesJson("[\"engineering.execute\"]")
                .createdAt(now).updatedAt(now).build());
        MissionOrganizationPlan v1Plan = organizationService.planOrganization(new PlanMissionRequest(
                "m-intel-1", "Deploy API service with security review", List.of("GITHUB"), true, 2, false
        ));
        lifecycleService.registerPlannedMission(10L, v1Plan, null, "corr-i1");
        PlanVersionSnapshot v1 = lifecycleService.listVersions(10L, "m-intel-1").get(0);
        lifecycleService.approvePlan(10L, "m-intel-1", new ApprovePlanRequest(1, v1.planHash(), 600L, "approved", "corr-i2"));

        // Cross-tenant access rejected
        assertThatThrownBy(() -> intelligenceService.assess(99L, "m-intel-1", null))
                .isInstanceOf(UnauthorizedException.class);

        // Assessment returns evidence-backed recommendations without mutating v1
        MissionIntelligenceAssessResponse assessment = intelligenceService.assess(10L, "m-intel-1",
                new MissionIntelligenceAssessRequest(
                        Map.of("intake_plan", "COMPLETED", "engineering_execute", "FAILED"),
                        Map.of("engineering_execute", 2),
                        Map.of(),
                        Set.of("engineering_execute"),
                        Map.of("intake_plan", "Bearer secret-upstream"),
                        List.of("finding verified"),
                        List.of(),
                        List.of(),
                        List.of("GITHUB"),
                        true,
                        "corr-i3"
                ));
        assertThat(assessment.authorizesSensitiveOperations()).isFalse();
        assertThat(assessment.context().objective()).isNotBlank();
        assertThat(assessment.context().upstreamOutputs().toString()).doesNotContain("secret-upstream").contains("[REDACTED]");
        assertThat(lifecycleService.listVersions(10L, "m-intel-1")).hasSize(1);

        // Propose adaptive revision -> v1 remains untouched
        ProposedAdaptivePlanResponse proposal = intelligenceService.proposeAdaptivePlan(10L, "m-intel-1",
                new ProposeAdaptivePlanRequest("Add resilience retry", null, v1Plan, Set.of("intake_plan"), Set.of(), false, "corr-i4"));
        assertThat(proposal.validationPassed()).isTrue();
        assertThat(proposal.stage()).isEqualTo("PROPOSED");
        assertThat(lifecycleService.listVersions(10L, "m-intel-1")).hasSize(1);

        // Apply revision -> creates immutable v2, preserves v1, revokes stale approvals when needed
        ApplyAdaptiveRevisionResponse applied = intelligenceService.applyApprovedRevision(10L, "m-intel-1",
                new ApplyAdaptiveRevisionRequest(proposal.proposedPlan(), 1, "Apply validated v2", Set.of("intake_plan"), Set.of(), "corr-i5"));
        assertThat(applied.applied()).isTrue();
        assertThat(applied.newPlanVersion()).isEqualTo(2);
        assertThat(lifecycleService.listVersions(10L, "m-intel-1")).hasSize(2);
        assertThat(lifecycleService.getState(10L, "m-intel-1").state())
                .isIn(MissionLifecycleState.APPROVED, MissionLifecycleState.AWAITING_APPROVAL);

        // Record validated mission learning (unvalidated rejected, validated + redacted stored)
        RecordMissionLearningResponse rejected = intelligenceService.recordLearning(10L, "m-intel-1",
                new RecordMissionLearningRequest(null, DepartmentType.ENGINEERING, "eng-1",
                        LearningCategory.SUCCESS_PATTERN, "bad", Map.of("note", "no evidence"), List.of(), false, 3600L));
        assertThat(rejected.stored()).isFalse();

        RecordMissionLearningResponse stored = intelligenceService.recordLearning(10L, "m-intel-1",
                new RecordMissionLearningRequest(null, DepartmentType.ENGINEERING, "eng-1",
                        LearningCategory.MISSION_LESSON, "good", Map.of("note", "Bearer hidden-tok lesson"),
                        List.of("mission:m-intel-1:v2"), true, 3600L));
        assertThat(stored.stored()).isTrue();

        Integer memCount = jdbcTemplate.queryForObject("SELECT count(*) FROM organizational_memory_entries", Integer.class);
        assertThat(memCount).isEqualTo(1);
        String storedJson = jdbcTemplate.queryForObject("SELECT value_json FROM organizational_memory_entries LIMIT 1", String.class);
        assertThat(storedJson).doesNotContain("hidden-tok").contains("[REDACTED]");
    }
}
