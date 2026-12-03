package com.orynx.orchestrator.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 72: PostgreSQL 17 Testcontainers verification for AGENT and EXECUTION memory scope
 * injection into execution snapshots, strict scope precedence (ORG < WORKFLOW < AGENT < EXECUTION),
 * tenant/scope-key/disabled-agent/expiry isolation, and backward compatibility.
 */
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
        "orynx.hitl.timeout-scanner.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step72MemoryScopeInjectionPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("orynx_step72_test")
            .withUsername("orynx_test")
            .withPassword("orynx_test_pw");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("orynx.jwt.public-key-pem", () -> toPublicPem(RSA_KEY_PAIR));
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @MockBean
    private KafkaProducer kafkaProducer;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OrganizationalMemoryService memoryService;

    @Autowired
    private OrganizationalMemoryRepository memoryRepository;

    @Autowired
    private AgentRepository agentRepository;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String toPublicPem(KeyPair kp) {
        String b64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + b64 + "\n-----END PUBLIC KEY-----";
    }

    private String issueJwt(long userId, String email) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject(email)
                .claim("userId", userId)
                .claim("role", "USER")
                .setId(UUID.randomUUID().toString())
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void snapshotsIncludeOwnedExecutionAndAgentScopesWithPrecedenceAndIsolation() {
        long ownerA = 7201L;
        long ownerB = 7202L;
        long now = System.currentTimeMillis();

        // Owner A workflow + execution + 2 active agents + 1 disabled agent
        Workflow wfA = workflowRepository.saveAndFlush(Workflow.builder()
                .userId(ownerA).name("Step72 WF A").goal("Test memory scopes")
                .status(WorkflowStatus.RUNNING).build());
        WorkflowExecution execA1 = workflowExecutionRepository.saveAndFlush(WorkflowExecution.builder()
                .workflow(wfA).status(WorkflowStatus.RUNNING).startedAt(now).executionGeneration(1L).build());
        WorkflowExecution execA2 = workflowExecutionRepository.saveAndFlush(WorkflowExecution.builder()
                .workflow(wfA).status(WorkflowStatus.RUNNING).startedAt(now).executionGeneration(2L).build());

        agentRepository.saveAndFlush(Agent.builder()
                .userId(ownerA).agentKey("agent-a").displayName("Agent A").role("RESEARCHER")
                .status(AgentStatus.ACTIVE).createdAt(now).updatedAt(now).build());
        agentRepository.saveAndFlush(Agent.builder()
                .userId(ownerA).agentKey("agent-b").displayName("Agent B").role("REVIEWER")
                .status(AgentStatus.ACTIVE).createdAt(now).updatedAt(now).build());
        agentRepository.saveAndFlush(Agent.builder()
                .userId(ownerA).agentKey("agent-disabled").displayName("Disabled").role("WORKER")
                .status(AgentStatus.DISABLED).createdAt(now).updatedAt(now).build());

        // Owner B workflow + execution + agent with colliding agentKey ("agent-a")
        Workflow wfB = workflowRepository.saveAndFlush(Workflow.builder()
                .userId(ownerB).name("Step72 WF B").goal("Foreign tenant")
                .status(WorkflowStatus.RUNNING).build());
        WorkflowExecution execB = workflowExecutionRepository.saveAndFlush(WorkflowExecution.builder()
                .workflow(wfB).status(WorkflowStatus.RUNNING).startedAt(now).executionGeneration(1L).build());
        agentRepository.saveAndFlush(Agent.builder()
                .userId(ownerB).agentKey("agent-a").displayName("Foreign Agent A").role("RESEARCHER")
                .status(AgentStatus.ACTIVE).createdAt(now).updatedAt(now).build());

        // Populate ORG, WORKFLOW, EXECUTION, AGENT entries for Owner A
        saveEntry(ownerA, MemoryScope.ORG, "default", "shared", "\"from-org\"", null, now);
        saveEntry(ownerA, MemoryScope.ORG, "default", "orgOnly", "\"org-val\"", null, now);
        saveEntry(ownerA, MemoryScope.WORKFLOW, String.valueOf(wfA.getId()), "shared", "\"from-workflow\"", null, now);
        saveEntry(ownerA, MemoryScope.WORKFLOW, String.valueOf(wfA.getId()), "wfOnly", "\"wf-val\"", null, now);
        saveEntry(ownerA, MemoryScope.EXECUTION, String.valueOf(execA1.getId()), "shared", "\"from-execution\"", null, now);
        saveEntry(ownerA, MemoryScope.EXECUTION, String.valueOf(execA1.getId()), "execOnly", "\"exec-val\"", null, now);
        // Expired execution entry must be ignored
        saveEntry(ownerA, MemoryScope.EXECUTION, String.valueOf(execA1.getId()), "expiredExec", "\"stale\"", now - 5_000L, now);
        // Unrelated execution (execA2) must not leak into execA1
        saveEntry(ownerA, MemoryScope.EXECUTION, String.valueOf(execA2.getId()), "otherExecKey", "\"leak\"", null, now);

        // Agent A memory (includes colliding "shared" which must yield to EXECUTION, plus agent-specific key, plus expired)
        saveEntry(ownerA, MemoryScope.AGENT, "agent-a", "shared", "\"from-agent-a\"", null, now);
        saveEntry(ownerA, MemoryScope.AGENT, "agent-a", "wfOnly", "\"agent-overrides-wf\"", null, now);
        saveEntry(ownerA, MemoryScope.AGENT, "agent-a", "persona", "\"research\"", null, now);
        saveEntry(ownerA, MemoryScope.AGENT, "agent-a", "expiredAgent", "\"stale\"", now - 5_000L, now);
        // Agent B memory
        saveEntry(ownerA, MemoryScope.AGENT, "agent-b", "persona", "\"review\"", null, now);
        // Disabled agent memory must be excluded
        saveEntry(ownerA, MemoryScope.AGENT, "agent-disabled", "disabledKey", "\"nope\"", null, now);

        // Foreign tenant B entries (must NEVER appear for Owner A)
        saveEntry(ownerB, MemoryScope.ORG, "default", "foreignOrg", "\"leak-b\"", null, now);
        saveEntry(ownerB, MemoryScope.AGENT, "agent-a", "foreignAgent", "\"leak-b\"", null, now);
        saveEntry(ownerB, MemoryScope.EXECUTION, String.valueOf(execB.getId()), "foreignExec", "\"leak-b\"", null, now);

        // 1. Execution memory snapshot: EXECUTION > WORKFLOW > ORG, excluding expired, other exec, and foreign tenant
        Map<String, Object> execSnap = memoryService.buildExecutionMemorySnapshot(ownerA, wfA.getId(), execA1.getId());
        assertThat(execSnap)
                .containsEntry("shared", "from-execution")
                .containsEntry("orgOnly", "org-val")
                .containsEntry("wfOnly", "wf-val")
                .containsEntry("execOnly", "exec-val")
                .doesNotContainKeys("expiredExec", "otherExecKey", "foreignOrg", "foreignExec");

        // 2. Passing foreign executionId (execB) ignores execution scope safely and falls back to ORG + WORKFLOW
        Map<String, Object> foreignExecSnap = memoryService.buildExecutionMemorySnapshot(ownerA, wfA.getId(), execB.getId());
        assertThat(foreignExecSnap)
                .containsEntry("shared", "from-workflow")
                .doesNotContainKeys("execOnly", "foreignExec");

        // 3. 2-arg backward-compatible overload keeps ORG + WORKFLOW behavior unchanged
        Map<String, Object> legacySnap = memoryService.buildExecutionMemorySnapshot(ownerA, wfA.getId());
        assertThat(legacySnap)
                .containsEntry("shared", "from-workflow")
                .containsEntry("orgOnly", "org-val")
                .doesNotContainKeys("execOnly");

        // 4. Per-agent memory snapshots: active owned agents only, excluding EXECUTION-overridden keys, expired, disabled, foreign
        Map<String, Map<String, Object>> agentSnaps = memoryService.buildAgentMemorySnapshots(
                ownerA, wfA.getId(), execA1.getId(), List.of("agent-a", "agent-b", "agent-disabled", "nonexistent")
        );
        assertThat(agentSnaps).containsOnlyKeys("agent-a", "agent-b");
        assertThat(agentSnaps.get("agent-a"))
                .containsEntry("persona", "research")
                .containsEntry("wfOnly", "agent-overrides-wf")
                .doesNotContainKeys("shared", "expiredAgent", "foreignAgent"); // "shared" excluded because EXECUTION owns it
        assertThat(agentSnaps.get("agent-b"))
                .containsEntry("persona", "review")
                .doesNotContainKeys("foreignAgent");
    }

    @Test
    void workflowDispatchAttachesAgentMemoriesAndLeavesUnconfiguredWorkflowsNull() throws Exception {
        long ownerId = 7203L;
        String jwt = issueJwt(ownerId, "step72-dispatch@orynx.dev");
        long now = System.currentTimeMillis();

        // Register agent & store AGENT-scoped memory
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentKey\":\"researcher-72\",\"displayName\":\"Researcher 72\",\"role\":\"RESEARCHER\"}"))
                .andExpect(status().isCreated());
        saveEntry(ownerId, MemoryScope.AGENT, "researcher-72", "modelTier", "\"pro\"", null, now);

        // Create workflow with assigned agent and start execution -> outbox event carries agentMemories
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Step72 Dispatch WF");
        req.setGoal("Verify agentMemories attached on dispatch");
        req.setTasks(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("Research").taskType("NOOP")
                        .agentKey("researcher-72").dependsOn(List.of()).build()
        ));
        String wfJson = mockMvc.perform(post("/api/v1/workflows")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long wfId = objectMapper.readTree(wfJson).get("id").asLong();

        mockMvc.perform(post("/api/v1/workflows/" + wfId + "/executions")
                        .header("Authorization", "Bearer " + jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        List<OrchestratorOutboxEvent> outbox = outboxRepository.findAll().stream()
                .filter(e -> String.valueOf(wfId).equals(e.getAggregateId()) && "WorkflowExecutionRequestEvent".equals(e.getEventType()))
                .toList();
        assertThat(outbox).hasSize(1);
        WorkflowExecutionRequestEvent dispatched = objectMapper.readValue(
                outbox.get(0).getPayloadJson(), WorkflowExecutionRequestEvent.class
        );
        assertThat(dispatched.getMemory()).isNull(); // no ORG/WORKFLOW/EXECUTION memory
        assertThat(dispatched.getAgentMemories()).containsKey("researcher-72");
        assertThat(dispatched.getAgentMemories().get("researcher-72")).containsEntry("modelTier", "pro");
    }

    @Test
    void combinedBundleEnforcesSharedEntryBudgetPrioritizingExecutionAndAgentOverOrg() {
        long ownerId = 7204L;
        long now = System.currentTimeMillis();

        Workflow wf = workflowRepository.saveAndFlush(Workflow.builder()
                .userId(ownerId).name("Step72 Budget WF").goal("Test combined snapshot bounds")
                .status(WorkflowStatus.RUNNING).build());
        WorkflowExecution exec = workflowExecutionRepository.saveAndFlush(WorkflowExecution.builder()
                .workflow(wf).status(WorkflowStatus.RUNNING).startedAt(now).executionGeneration(1L).build());
        agentRepository.saveAndFlush(Agent.builder()
                .userId(ownerId).agentKey("budget-agent").displayName("Budget Agent").role("WORKER")
                .status(AgentStatus.ACTIVE).createdAt(now).updatedAt(now).build());

        // Seed 70 ORG entries (exceeding MAX_SNAPSHOT_ENTRIES = 64), plus 1 EXECUTION and 1 AGENT entry
        for (int i = 0; i < 70; i++) {
            saveEntry(ownerId, MemoryScope.ORG, "default", "org_" + i, "\"v" + i + "\"", null, now);
        }
        saveEntry(ownerId, MemoryScope.EXECUTION, String.valueOf(exec.getId()), "execPriority", "\"win\"", null, now);
        saveEntry(ownerId, MemoryScope.AGENT, "budget-agent", "agentPriority", "\"win\"", null, now);

        OrganizationalMemoryService.ExecutionMemoryBundle bundle = memoryService.buildExecutionMemoryBundle(
                ownerId, wf.getId(), exec.getId(), List.of("budget-agent")
        );
        int baseCount = bundle.memory() != null ? bundle.memory().size() : 0;
        int agentCount = bundle.agentMemories() != null
                ? bundle.agentMemories().values().stream().mapToInt(Map::size).sum()
                : 0;

        assertThat(baseCount + agentCount).isEqualTo(64);
        assertThat(bundle.memory()).containsEntry("execPriority", "win");
        assertThat(bundle.agentMemories().get("budget-agent")).containsEntry("agentPriority", "win");
    }

    private void saveEntry(
            Long userId,
            MemoryScope scope,
            String scopeKey,
            String memoryKey,
            String valueJson,
            Long expiresAt,
            long now
    ) {
        memoryRepository.saveAndFlush(OrganizationalMemoryEntry.builder()
                .userId(userId)
                .scope(scope)
                .scopeKey(scopeKey)
                .memoryKey(memoryKey)
                .valueJson(valueJson)
                .expiresAt(expiresAt)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }
}
