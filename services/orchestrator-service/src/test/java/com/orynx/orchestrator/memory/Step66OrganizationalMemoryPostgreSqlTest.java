package com.orynx.orchestrator.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxEvent;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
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
import org.springframework.test.web.servlet.MvcResult;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
class Step66OrganizationalMemoryPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step66_test")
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
    private MockMvc mockMvc;

    @Autowired
    private OrganizationalMemoryRepository memoryRepository;

    @Autowired
    private OrganizationalMemoryService memoryService;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private com.orynx.orchestrator.execution.ExecutionEventConsumer executionEventConsumer;

    @Autowired
    private com.orynx.orchestrator.workflow.task.WorkflowTaskRepository workflowTaskRepository;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void crudUpsertLookupFilteredListAndDeleteWithTenantIsolation() throws Exception {
        long ownerId = 6601L;
        long otherId = 6602L;
        String ownerJwt = mintJwt(ownerId);
        String otherJwt = mintJwt(otherId);

        // Register an agent owned by ownerId for AGENT scope + sourceAgentKey validation
        mockMvc.perform(post("/api/v1/agents")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentKey", "mem-agent",
                                "displayName", "Memory Agent",
                                "role", "PLANNER"
                        ))))
                .andExpect(status().isCreated());

        // 1. Create ORG memory entry (201 Created)
        MvcResult createRes = mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "deploy.region",
                                "value", Map.of("region", "us-east-1", "tier", 2),
                                "tags", List.of("infra", "prod_env"),
                                "sourceAgentKey", "mem-agent"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scope").value("ORG"))
                .andExpect(jsonPath("$.scopeKey").value("default"))
                .andExpect(jsonPath("$.memoryKey").value("deploy.region"))
                .andExpect(jsonPath("$.value.region").value("us-east-1"))
                .andExpect(jsonPath("$.sourceAgentKey").value("mem-agent"))
                .andExpect(jsonPath("$.version").value(0))
                .andReturn();

        long entryId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 2. Upsert same key -> 200 OK & version increments
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "deploy.region",
                                "value", Map.of("region", "eu-west-1", "tier", 1),
                                "tags", List.of("infra", "prod_env")
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(entryId))
                .andExpect(jsonPath("$.value.region").value("eu-west-1"))
                .andExpect(jsonPath("$.version").value(1));

        // 3. Lookup & GET by ID
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", ownerJwt)
                        .param("scope", "ORG")
                        .param("memoryKey", "deploy.region"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value.region").value("eu-west-1"));

        mockMvc.perform(get("/api/v1/memory/" + entryId)
                        .header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memoryKey").value("deploy.region"));

        // 4. Filtered list (tag with underscore must match exact tag, keyPrefix must match exact prefix)
        mockMvc.perform(get("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .param("scope", "ORG")
                        .param("tag", "prod_env")
                        .param("keyPrefix", "deploy."))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(entryId));

        // 5. Cross-tenant isolation: other user sees 404 on get/lookup/delete and empty list
        mockMvc.perform(get("/api/v1/memory/" + entryId).header("Authorization", otherJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", otherJwt)
                        .param("scope", "ORG")
                        .param("memoryKey", "deploy.region"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory").header("Authorization", otherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));
        mockMvc.perform(delete("/api/v1/memory/" + entryId).header("Authorization", otherJwt))
                .andExpect(status().isNotFound());

        // Cross-tenant AGENT scope, WORKFLOW scope, EXECUTION scope, and sourceAgentKey/sourceExecutionId return 404
        CreateWorkflowTaskRequest wfTask = new CreateWorkflowTaskRequest();
        wfTask.setTaskKey("t1");
        wfTask.setName("T1");
        wfTask.setTaskType("NOOP");
        CreateWorkflowRequest wfReq = new CreateWorkflowRequest();
        wfReq.setName("Owner WF");
        wfReq.setGoal("Ownership check");
        wfReq.setTasks(List.of(wfTask));
        Workflow ownerWf = workflowService.createWorkflow(wfReq, ownerId);
        WorkflowExecutionResponse ownerExec = workflowService.startExecution(ownerWf.getId(), null, ownerId);

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", otherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "AGENT",
                                "scopeKey", "mem-agent",
                                "memoryKey", "k1",
                                "value", "v1"
                        ))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", otherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "WORKFLOW",
                                "scopeKey", String.valueOf(ownerWf.getId()),
                                "memoryKey", "k1",
                                "value", "v1"
                        ))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", otherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "EXECUTION",
                                "scopeKey", String.valueOf(ownerExec.getId()),
                                "memoryKey", "k1",
                                "value", "v1"
                        ))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", otherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "k1",
                                "value", "v1",
                                "sourceAgentKey", "mem-agent"
                        ))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", otherJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "k1",
                                "value", "v1",
                                "sourceExecutionId", ownerExec.getId()
                        ))))
                .andExpect(status().isNotFound());

        // Optimistic-lock expectedVersion CAS check (409 Conflict on stale version)
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "deploy.region",
                                "value", Map.of("region", "ap-south-1"),
                                "expectedVersion", 1
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "deploy.region",
                                "value", Map.of("region", "stale-write"),
                                "expectedVersion", 1
                        ))))
                .andExpect(status().isConflict());

        mockMvc.perform(get("/api/v1/memory/" + entryId).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value.region").value("ap-south-1"))
                .andExpect(jsonPath("$.version").value(2));

        // 6. Owner deletes entry -> 204 No Content, subsequent GET returns 404
        mockMvc.perform(delete("/api/v1/memory/" + entryId).header("Authorization", ownerJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/memory/" + entryId).header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());
    }

    @Test
    void validationRejectsSecretsSensitiveKeysAndOversizedPayloadsWithoutLeakingValues() throws Exception {
        long ownerId = 6603L;
        String ownerJwt = mintJwt(ownerId);

        // Top-level sensitive key
        MvcResult r1 = mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "bad.key",
                                "value", Map.of("apiKey", "super-secret-raw-val")
                        ))))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(r1.getResponse().getContentAsString()).doesNotContain("super-secret-raw-val");

        // Nested sensitive key inside list
        MvcResult r2 = mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "bad.nested",
                                "value", Map.of("endpoints", List.of(Map.of("token", "tok-9999")))
                        ))))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(r2.getResponse().getContentAsString()).doesNotContain("tok-9999");

        // {{secret:...}} placeholder rejected
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "bad.placeholder",
                                "value", Map.of("header", "Bearer {{secret:PROD_KEY}}")
                        ))))
                .andExpect(status().isBadRequest());

        // Prefixed/hyphenated sensitive keys and raw credential patterns rejected without echoing values
        for (Map<String, String> badPayload : List.of(
                Map.of("x-api-key", "secret-val-1"),
                Map.of("db_password", "secret-val-2"),
                Map.of("note", "Bearer abcdefgh123456"),
                Map.of("jwt", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NSJ9.signature12345"),
                Map.of("dsn", "https://svc:mysecretpass@db.internal:5432/app"),
                Map.of("pem", "-----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----")
        )) {
            MvcResult badRes = mockMvc.perform(put("/api/v1/memory")
                            .header("Authorization", ownerJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "scope", "ORG",
                                    "memoryKey", "bad.pattern",
                                    "value", badPayload
                            ))))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            String body = badRes.getResponse().getContentAsString();
            assertThat(body)
                    .doesNotContain("secret-val-1")
                    .doesNotContain("secret-val-2")
                    .doesNotContain("abcdefgh123456")
                    .doesNotContain("signature12345")
                    .doesNotContain("mysecretpass")
                    .doesNotContain("MIIE");
        }

        // Mutually exclusive ttlSeconds & expiresAt rejected
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "bad.ttl",
                                "value", "ok",
                                "ttlSeconds", 60,
                                "expiresAt", System.currentTimeMillis() + 60_000L
                        ))))
                .andExpect(status().isBadRequest());

        // Oversized value (> 16KB) rejected
        String large = "x".repeat(17_000);
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "bad.size",
                                "value", large
                        ))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void expiredEntriesAreExcludedFromReadsAndExecutionSnapshot() throws Exception {
        long ownerId = 6604L;
        String ownerJwt = mintJwt(ownerId);

        long now = System.currentTimeMillis();
        OrganizationalMemoryEntry expired = memoryRepository.saveAndFlush(OrganizationalMemoryEntry.builder()
                .userId(ownerId)
                .scope(MemoryScope.ORG)
                .scopeKey("default")
                .memoryKey("stale.config")
                .valueJson("{\"enabled\":false}")
                .expiresAt(now - 5_000L)
                .createdAt(now - 10_000L)
                .updatedAt(now - 10_000L)
                .build());

        mockMvc.perform(get("/api/v1/memory/" + expired.getId()).header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", ownerJwt)
                        .param("scope", "ORG")
                        .param("memoryKey", "stale.config"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory").header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));

        // Expired entry is also excluded from execution memory snapshot
        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("step1");
        t1.setName("Step 1");
        t1.setTaskType("NOOP");
        CreateWorkflowRequest wfReq = new CreateWorkflowRequest();
        wfReq.setName("Expiry Snapshot WF");
        wfReq.setGoal("Confirm expired memory is omitted from execution snapshot");
        wfReq.setTasks(List.of(t1));
        Workflow wf = workflowService.createWorkflow(wfReq, ownerId);
        assertThat(memoryService.buildExecutionMemorySnapshot(ownerId, wf.getId())).isNull();
    }

    @Test
    void dagExecutionInjectsMergedOrgAndWorkflowMemorySnapshotAndPreservesNullWhenEmpty() throws Exception {
        long ownerWithMem = 6605L;
        long ownerWithoutMem = 6606L;
        String memJwt = mintJwt(ownerWithMem);

        // 1. Workflow without memory has memory == null in dispatched event
        CreateWorkflowTaskRequest noMemTask = new CreateWorkflowTaskRequest();
        noMemTask.setTaskKey("step1");
        noMemTask.setName("NoMem");
        noMemTask.setTaskType("NOOP");
        CreateWorkflowRequest noMemReq = new CreateWorkflowRequest();
        noMemReq.setName("No Memory WF");
        noMemReq.setGoal("Verify backward compatibility when no memory exists");
        noMemReq.setTasks(List.of(noMemTask));

        Workflow wfNoMem = workflowService.createWorkflow(noMemReq, ownerWithoutMem);
        WorkflowExecutionResponse execNoMem = workflowService.startExecution(wfNoMem.getId(), null, ownerWithoutMem);
        List<OrchestratorOutboxEvent> noMemEvents = outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(wfNoMem.getId()));
        assertThat(noMemEvents).isNotEmpty();
        JsonNode noMemPayload = objectMapper.readTree(noMemEvents.get(0).getPayloadJson());
        assertThat(noMemPayload.get("executionId").asLong()).isEqualTo(execNoMem.getId());
        assertThat(noMemPayload.get("memory").isNull()).isTrue();

        // 2. Workflow with ORG + WORKFLOW memory and {{memory.<path>}} expression
        CreateWorkflowTaskRequest memTask = new CreateWorkflowTaskRequest();
        memTask.setTaskKey("fetch");
        memTask.setName("Fetch With Memory");
        memTask.setTaskType("HTTP_CALL");
        memTask.setConfig(Map.of(
                "url", "https://api.example.com/v1/{{memory.env.region}}/items",
                "method", "GET"
        ));
        CreateWorkflowRequest memWfReq = new CreateWorkflowRequest();
        memWfReq.setName("Memory Aware WF");
        memWfReq.setGoal("Verify memory snapshot injection and DagValidator support");
        memWfReq.setTasks(List.of(memTask));

        Workflow wfMem = workflowService.createWorkflow(memWfReq, ownerWithMem);

        // Seed ORG default and WORKFLOW override
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", memJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG",
                                "memoryKey", "env",
                                "value", Map.of("region", "us-east-1", "orgOnly", true)
                        ))))
                .andExpect(status().isCreated());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", memJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "WORKFLOW",
                                "scopeKey", String.valueOf(wfMem.getId()),
                                "memoryKey", "env",
                                "value", Map.of("region", "eu-central-1", "wfOnly", "yes")
                        ))))
                .andExpect(status().isCreated());

        WorkflowExecutionResponse execMem = workflowService.startExecution(wfMem.getId(), null, ownerWithMem);
        List<OrchestratorOutboxEvent> memEvents = outboxRepository.findByAggregateIdOrderByIdAsc(String.valueOf(wfMem.getId()));
        assertThat(memEvents).isNotEmpty();
        JsonNode memPayload = objectMapper.readTree(memEvents.get(0).getPayloadJson());
        assertThat(memPayload.get("executionId").asLong()).isEqualTo(execMem.getId());
        assertThat(memPayload.get("memory").get("env").get("region").asText()).isEqualTo("eu-central-1");
        assertThat(memPayload.get("memory").get("env").get("wfOnly").asText()).isEqualTo("yes");
    }

    @Test
    void postTaskMemoryWriteBackIsolatesFailuresWithoutRollingBackCompletedTask() throws Exception {
        long userId = 6610L;
        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName("wf-writeback-isolation");
        createReq.setGoal("Test write-back isolation");
        createReq.setTasks(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("step1")
                        .name("Step 1")
                        .taskType("ECHO")
                        .config(Map.of(
                                "message", "ok",
                                "memoryWrites", List.of(
                                        Map.of("scope", "EXECUTION", "memoryKey", "valid_note", "sourcePath", "output.note"),
                                        Map.of("scope", "EXECUTION", "memoryKey", "bad_secret", "sourcePath", "output.secret")
                                )
                        ))
                        .build()
        ));

        Workflow wf = workflowService.createWorkflow(createReq, userId);
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, userId);

        executionEventConsumer.consumeTaskCompleted(
                com.orynx.orchestrator.execution.event.TaskCompletedEvent.builder()
                        .workflowId(wf.getId())
                        .executionId(exec.getId())
                        .taskKey("step1")
                        .taskName("Step 1")
                        .executionOrder(1)
                        .generation(1L)
                        .success(true)
                        .outputJson("{\"note\":\"persisted-safely\",\"secret\":\"Bearer secret-tok-12345\"}")
                        .build()
        );

        var savedTask = workflowTaskRepository.findByWorkflowIdAndTaskKey(wf.getId(), "step1").orElseThrow();
        assertThat(savedTask.getStatus()).isEqualTo(com.orynx.orchestrator.workflow.task.TaskStatus.COMPLETED);

        assertThat(memoryRepository.findByUserIdAndScopeAndScopeKeyAndMemoryKey(
                userId, MemoryScope.EXECUTION, String.valueOf(exec.getId()), "valid_note")).isPresent();
        assertThat(memoryRepository.findByUserIdAndScopeAndScopeKeyAndMemoryKey(
                userId, MemoryScope.EXECUTION, String.valueOf(exec.getId()), "bad_secret")).isEmpty();
    }
}
