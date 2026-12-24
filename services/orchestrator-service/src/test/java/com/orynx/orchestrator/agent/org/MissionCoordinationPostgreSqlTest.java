package com.orynx.orchestrator.agent.org;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentMessageRepository;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.agent.org.MissionCoordinationDtos.*;
import com.orynx.orchestrator.agent.org.MissionOrganizationDtos.*;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.memory.OrganizationalMemoryService;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.junit.jupiter.api.*;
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
class MissionCoordinationPostgreSqlTest {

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
            .withDatabaseName("orynx_mission_coord_test")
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

    @Autowired private MissionCoordinationService coordinationService;
    @Autowired private MissionOrganizationService organizationService;
    @Autowired private MissionLifecycleService lifecycleService;
    @Autowired private AgentRepository agentRepository;
    @Autowired private AgentMessageRepository agentMessageRepository;
    @Autowired private OrganizationalMemoryService memoryService;
    @Autowired private WorkflowEventRecorder eventRecorder;
    @Autowired private com.orynx.orchestrator.workflow.WorkflowRepository workflowRepository;
    @Autowired private com.orynx.orchestrator.execution.WorkflowExecutionRepository workflowExecutionRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_events");
        jdbcTemplate.execute("DELETE FROM agent_messages");
        jdbcTemplate.execute("DELETE FROM organizational_memory_entries");
        jdbcTemplate.execute("DELETE FROM mission_audit_events");
        jdbcTemplate.execute("DELETE FROM mission_approvals");
        jdbcTemplate.execute("DELETE FROM mission_plan_versions");
        jdbcTemplate.execute("DELETE FROM missions");
        jdbcTemplate.execute("DELETE FROM execution_events");
        jdbcTemplate.execute("DELETE FROM workflow_executions");
        jdbcTemplate.execute("DELETE FROM workflows");
        jdbcTemplate.execute("DELETE FROM agents");
    }

    private long seedWorkflow(long userId, String name) {
        return workflowRepository.saveAndFlush(com.orynx.orchestrator.workflow.Workflow.builder()
                .userId(userId)
                .name(name)
                .goal("phase5b-test")
                .status(com.orynx.orchestrator.workflow.WorkflowStatus.CREATED)
                .currentVersion(1)
                .build()).getId();
    }

    private long seedExecution(long workflowId) {
        var wf = workflowRepository.findById(workflowId).orElseThrow();
        return workflowExecutionRepository.saveAndFlush(com.orynx.orchestrator.execution.WorkflowExecution.builder()
                .workflow(wf)
                .userId(wf.getUserId())
                .status(com.orynx.orchestrator.workflow.WorkflowStatus.RUNNING)
                .executionGeneration(1L)
                .startedAt(System.currentTimeMillis())
                .build()).getId();
    }

    private void seedAgent(long userId, String agentKey, String role, String capsJson) {
        long now = System.currentTimeMillis();
        agentRepository.saveAndFlush(Agent.builder()
                .userId(userId)
                .agentKey(agentKey)
                .displayName(agentKey)
                .role(role)
                .status(AgentStatus.ACTIVE)
                .allowedCapabilitiesJson(capsJson)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    @Test
    void persistsDelegationsDeduplicatesConcurrentlyAndSurvivesServiceRecreation() throws Exception {
        long wfId = seedWorkflow(10L, "p5b-delegation");
        long execId = seedExecution(wfId);
        seedAgent(10L, "coord-10", "COORDINATOR", "[\"workflow.orchestrate\"]");
        seedAgent(10L, "res-10", "RESEARCHER", "[\"knowledge.read\"]");
        seedAgent(20L, "res-20", "RESEARCHER", "[\"knowledge.read\"]");

        DelegationRequest req = new DelegationRequest(
                10L, "m-p5b", wfId, execId, "intake_plan", "research_gather",
                "coord-10", "res-10", DelegationMessageType.DELEGATE,
                List.of("knowledge.read"), Map.of(), Map.of(),
                Map.of("auth", "Bearer top-secret-jwt", "topic", "Q4"),
                "corr-p5b-1", 0, 3, System.currentTimeMillis() + 60_000L, 0, 2
        );

        // Concurrent delegation race: exactly 1 inserts, 1 rejected as duplicate by PG ON CONFLICT
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    DelegationRecord rec = coordinationService.delegate(10L, req);
                    if (rec.accepted()) acceptedCount.incrementAndGet();
                    else rejectedCount.incrementAndGet();
                    return null;
                }));
            }
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(acceptedCount.get()).isEqualTo(1);
        assertThat(rejectedCount.get()).isEqualTo(1);

        // Cross-tenant isolation: user 20 cannot delegate using user 10's sender or read user 10's messages
        assertThatThrownBy(() -> coordinationService.delegate(20L, new DelegationRequest(
                20L, "m-p5b", wfId, execId, "intake_plan", "research_gather",
                "coord-10", "res-20", DelegationMessageType.DELEGATE,
                List.of("knowledge.read"), Map.of(), Map.of(), Map.of(), "corr-x",
                0, 3, System.currentTimeMillis() + 60_000L, 0, 2
        ))).isInstanceOf(UnauthorizedException.class);
        assertThat(coordinationService.listDelegations(20L, "m-p5b", wfId, execId)).isEmpty();

        // Simulate service recreation reading directly from PostgreSQL agent_messages
        MissionCoordinationService recreated = new MissionCoordinationService(
                agentRepository, agentMessageRepository, memoryService, lifecycleService, organizationService, eventRecorder
        );
        List<DelegationRecord> persisted = recreated.listDelegations(10L, "m-p5b", wfId, execId);
        assertThat(persisted).hasSize(1);
        assertThat(persisted.get(0).correlationId()).isEqualTo("corr-p5b-1");
        assertThat(persisted.get(0).persistedToAgentMessages()).isTrue();

        String storedPayload = jdbcTemplate.queryForObject(
                "SELECT payload_json FROM agent_messages WHERE workflow_id = ?", String.class, wfId);
        assertThat(storedPayload).doesNotContain("top-secret-jwt").contains("[REDACTED]");

        // Verify atomic transactional outbox publication for agent-messages (exactly 1 row, redacted)
        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM orchestrator_outbox_events WHERE topic = 'agent-messages' AND event_type = 'AgentMessageEvent' AND aggregate_id = ?",
                Integer.class, "agent-exec:" + execId);
        assertThat(outboxCount).isEqualTo(1);
        String outboxPayload = jdbcTemplate.queryForObject(
                "SELECT payload_json FROM orchestrator_outbox_events WHERE topic = 'agent-messages' AND aggregate_id = ?",
                String.class, "agent-exec:" + execId);
        assertThat(outboxPayload).contains("corr-p5b-1").doesNotContain("top-secret-jwt").contains("[REDACTED]");
    }

    @Test
    void fullMultiAgentCoordinationLifecycleWithSharedMemoryPeerReviewConflictAndGovernedAdaptation() {
        long wfId = seedWorkflow(10L, "p5b-e2e");
        long execId = seedExecution(wfId);
        MissionOrganizationPlan plan = organizationService.planOrganization(new PlanMissionRequest(
                "m-e2e", "Research data and build API endpoint with security review", List.of(), true, 2, false
        ));
        lifecycleService.registerPlannedMission(10L, plan, wfId, "corr-e2e-0");

        for (AgentDefinition a : plan.agents()) {
            seedAgent(10L, a.agentKey(), a.role().name(), "[\"" + String.join("\",\"", a.capabilityRequirements()) + "\"]");
        }

        String coordKey = plan.agents().stream().filter(a -> a.role() == AgentRoleType.COORDINATOR).findFirst().orElseThrow().agentKey();
        String resKey = plan.agents().stream().filter(a -> a.role() == AgentRoleType.RESEARCHER).findFirst().orElseThrow().agentKey();
        String engKey = plan.agents().stream().filter(a -> a.role() == AgentRoleType.ENGINEER).findFirst().orElseThrow().agentKey();
        String revKey = plan.agents().stream().filter(a -> a.role() == AgentRoleType.REVIEWER).findFirst().orElseThrow().agentKey();

        // 1. Coordinator delegates to researcher -> persisted in PG
        DelegationRecord dlg = coordinationService.delegate(10L, new DelegationRequest(
                10L, "m-e2e", wfId, execId, "intake_plan", "research_gather",
                coordKey, resKey, DelegationMessageType.DELEGATE, List.of("knowledge.read"),
                Map.of(), Map.of(), Map.of("goal", "research"), "corr-e2e-1",
                0, 3, System.currentTimeMillis() + 60_000L, 0, 2
        ));
        assertThat(dlg.accepted()).isTrue();

        // 2. Result handoff persisted in PG
        DelegationRecord handoff = coordinationService.delegate(10L, new DelegationRequest(
                10L, "m-e2e", wfId, execId, "research_gather", "engineering_execute",
                resKey, engKey, DelegationMessageType.RESULT_HANDOFF, List.of("engineering.execute"),
                Map.of(), Map.of(), Map.of("summary", "verified findings"), "corr-e2e-2",
                1, 3, System.currentTimeMillis() + 60_000L, 0, 2
        ));
        assertThat(handoff.accepted()).isTrue();

        // 3. Unvalidated finding blocked from trusted memory; validated + redacted finding persisted
        SharedContextWriteResponse rejectedMem = coordinationService.writeSharedContext(10L, new SharedContextWriteRequest(
                "m-e2e", wfId, DepartmentType.RESEARCH, resKey,
                MemoryKnowledgeType.VALIDATED_FINDING, "finding-a",
                Map.of("summary", "raw"), List.of(), false, 3600L
        ));
        assertThat(rejectedMem.stored()).isFalse();

        SharedContextWriteResponse storedMem = coordinationService.writeSharedContext(10L, new SharedContextWriteRequest(
                "m-e2e", wfId, DepartmentType.RESEARCH, resKey,
                MemoryKnowledgeType.VALIDATED_FINDING, "finding-a",
                Map.of("summary", "Bearer secret-mem-token verified"), List.of("exec:" + execId), true, 3600L
        ));
        assertThat(storedMem.stored()).isTrue();
        Integer memRows = jdbcTemplate.queryForObject("SELECT count(*) FROM organizational_memory_entries", Integer.class);
        assertThat(memRows).isEqualTo(1);

        // 4. Independent peer review: rework then approve; self-review rejected
        assertThat(coordinationService.evaluatePeerReview(new PeerReviewRequest(
                "m-e2e", "engineering_execute", engKey, engKey,
                Map.of("artifact_produced", true, "checks_passed", true),
                List.of("artifact_produced", "checks_passed"), 0, 2, null, false
        )).decision()).isEqualTo("SELF_REVIEW_REJECTED");

        assertThat(coordinationService.evaluatePeerReview(new PeerReviewRequest(
                "m-e2e", "engineering_execute", engKey, revKey,
                Map.of("artifact_produced", true, "checks_passed", false),
                List.of("artifact_produced", "checks_passed"), 0, 2, null, false
        )).decision()).isEqualTo("REWORK_REQUESTED");

        assertThat(coordinationService.evaluatePeerReview(new PeerReviewRequest(
                "m-e2e", "engineering_execute", engKey, revKey,
                Map.of("artifact_produced", true, "checks_passed", true),
                List.of("artifact_produced", "checks_passed"), 1, 2, null, false
        )).approved()).isTrue();

        // 5. Conflict resolution routes auth/governance strictly to human escalation
        ConflictResolutionDecision conflict = coordinationService.resolveConflict(new ConflictReportRequest(
                "m-e2e", "engineering_execute", ConflictType.COMPLETION_DISAGREEMENT, ConflictSeverity.HIGH,
                List.of(engKey, revKey), Map.of("checks", true), Map.of("checks", false), true, "high-risk", "corr-e2e-3"
        ));
        assertThat(conflict.requiresHumanEscalation()).isTrue();
        assertThat(conflict.resolvedByLlm()).isFalse();

        // 6. Adaptive org routes specialist reviewer addition through Phase 4 MissionLifecycleService
        AgentDefinition specialist = new AgentDefinition(
                "m-e2e-sec-spec", AgentRoleType.REVIEWER, DepartmentType.SECURITY,
                "Specialist Security Reviewer", "Review auth edge cases",
                List.of("review_auth"), List.of("security.audit"), List.of("internal.security"),
                Map.of(), Map.of(), Map.of("maxRetries", 2), Map.of(), "mission:m-e2e", "READY"
        );
        AdaptiveOrgChangeResult adapted = coordinationService.adaptOrganization(10L, "m-e2e", new AdaptiveOrgChangeRequest(
                AdaptiveOrgChangeType.ADD_SPECIALIST_REVIEWER, specialist, null, null, null, null,
                Set.of("intake_plan"), Set.of(), "Add specialist security reviewer", "corr-e2e-4"
        ));
        assertThat(adapted.applied()).isTrue();
        assertThat(adapted.newPlanVersion()).isEqualTo(2);
        assertThat(lifecycleService.listVersions(10L, "m-e2e")).hasSize(2);
        assertThat(coordinationService.listDelegations(10L, "m-e2e", wfId, execId)).hasSize(2);
    }
}
