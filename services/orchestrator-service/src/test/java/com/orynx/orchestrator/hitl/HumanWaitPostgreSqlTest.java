package com.orynx.orchestrator.hitl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.outbox.OrchestratorOutboxRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
        "orynx.hitl.timeout-scanner.enabled=false",
        "orynx.http-triggers.redis-fanout.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class HumanWaitPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_hitl_test")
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
    private WorkflowService workflowService;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private HumanWaitRepository humanWaitRepository;

    @Autowired
    private HumanWaitService humanWaitService;

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("approver" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Workflow createSampleWorkflow(long userId, String name) {
        CreateWorkflowTaskRequest t1 = new CreateWorkflowTaskRequest();
        t1.setTaskKey("step1");
        t1.setName("Step 1");
        t1.setTaskType("NOOP");

        CreateWorkflowTaskRequest t2 = new CreateWorkflowTaskRequest();
        t2.setTaskKey("step2");
        t2.setName("Step 2");
        t2.setTaskType("NOOP");
        t2.setDependsOn(List.of("step1"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("HITL verification");
        req.setTasks(List.of(t1, t2));
        return workflowService.createWorkflow(req, userId);
    }

    @Test
    void approvalLifecycleBlocksPrematureResumeAndHandlesConcurrentResponses() throws Exception {
        String user1Jwt = mintJwt(501L);
        String user2Jwt = mintJwt(502L);
        Workflow wf = createSampleWorkflow(501L, "Deploy Approval WF");
        WorkflowExecutionResponse exec = workflowService.startExecution(wf.getId(), null, 501L);

        String createWaitJson = objectMapper.writeValueAsString(Map.of(
                "workflowId", wf.getId(),
                "executionId", exec.getId(),
                "taskKey", "step1",
                "waitType", "APPROVAL",
                "prompt", "Approve production deployment",
                "timeoutSeconds", 600
        ));

        // Unauthenticated -> 401
        mockMvc.perform(post("/api/v1/human-waits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createWaitJson))
                .andExpect(status().isUnauthorized());

        // Cross-user IDOR -> 404
        mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", user2Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createWaitJson))
                .andExpect(status().isNotFound());

        // Owner creates wait -> 201 and auto-pauses execution
        MvcResult created = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createWaitJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.waitType").value("APPROVAL"))
                .andReturn();
        long waitId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

        WorkflowExecution pausedExec = workflowExecutionRepository.findById(exec.getId()).orElseThrow();
        assertThat(pausedExec.getStatus()).isEqualTo(WorkflowStatus.PAUSED);

        // Duplicate active wait for same (executionId, taskKey) -> 409
        mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createWaitJson))
                .andExpect(status().isConflict());

        // Manual resume while PENDING wait exists must be rejected (DAG cannot advance!)
        mockMvc.perform(patch("/api/v1/workflows/" + wf.getId() + "/executions/" + exec.getId() + "/resume")
                        .header("Authorization", user1Jwt))
                .andExpect(status().isBadRequest());

        // List pending waits for owner returns 1; user2 sees 0 and gets 404 on direct GET
        mockMvc.perform(get("/api/v1/human-waits")
                        .header("Authorization", user1Jwt)
                        .param("status", "PENDING")
                        .param("executionId", String.valueOf(exec.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        mockMvc.perform(get("/api/v1/human-waits/" + waitId)
                        .header("Authorization", user2Jwt))
                .andExpect(status().isNotFound());

        // Wrong executionId guard -> 400
        mockMvc.perform(post("/api/v1/human-waits/" + waitId + "/respond")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "executionId", exec.getId() + 999L,
                                "decision", "APPROVE"
                        ))))
                .andExpect(status().isBadRequest());

        // Secret syntax in payload -> 400
        mockMvc.perform(post("/api/v1/human-waits/" + waitId + "/respond")
                        .header("Authorization", user1Jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVE",
                                "payload", Map.of("key", "{{secret:TOKEN}}")
                        ))))
                .andExpect(status().isBadRequest());

        // Concurrent approval submissions: exactly 1 succeeds (200), 1 gets conflict (409)
        String approveBody = objectMapper.writeValueAsString(Map.of(
                "executionId", exec.getId(),
                "decision", "APPROVE",
                "comment", "Looks good",
                "payload", Map.of("ticket", "CHG-101")
        ));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> submit = () -> mockMvc.perform(post("/api/v1/human-waits/" + waitId + "/respond")
                            .header("Authorization", user1Jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(approveBody))
                    .andReturn().getResponse().getStatus();
            Future<Integer> f1 = pool.submit(submit);
            Future<Integer> f2 = pool.submit(submit);
            List<Integer> statuses = List.of(f1.get(), f2.get());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }

        // Verify wait state, audit metadata, resumed execution, and outbox event
        HumanWait approvedWait = humanWaitRepository.findById(waitId).orElseThrow();
        assertThat(approvedWait.getStatus()).isEqualTo(HumanWaitStatus.APPROVED);
        assertThat(approvedWait.getResumeDispatchStatus()).isEqualTo(ResumeDispatchStatus.DISPATCHED);
        assertThat(approvedWait.getRespondedByUserId()).isEqualTo(501L);
        assertThat(approvedWait.getRespondedByEmail()).isEqualTo("approver501@orynx.io");

        WorkflowExecution resumedExec = workflowExecutionRepository.findById(exec.getId()).orElseThrow();
        assertThat(resumedExec.getStatus()).isEqualTo(WorkflowStatus.RUNNING);
        assertThat(resumedExec.getExecutionGeneration()).isGreaterThan(1L);
        assertThat(outboxRepository.count()).isGreaterThan(0L);
    }

    @Test
    void signalRejectionTimeoutCancellationAndRetryResumeTransitions() throws Exception {
        String userJwt = mintJwt(601L);
        Workflow wf = createSampleWorkflow(601L, "Signal & Terminal WF");

        // 1. SIGNAL wait: wrong signalName rejected (400), matching signalName resumes (200)
        WorkflowExecutionResponse execSignal = workflowService.startExecution(wf.getId(), null, 601L);
        MvcResult sigRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execSignal.getId(),
                                "waitType", "SIGNAL",
                                "expectedSignalName", "qa_passed",
                                "prompt", "Send qa_passed signal"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long sigWaitId = objectMapper.readTree(sigRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/v1/human-waits/" + sigWaitId + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("signalName", "wrong_signal"))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/human-waits/" + sigWaitId + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "signalName", "qa_passed",
                                "payload", Map.of("build", 42)
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SIGNALLED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));

        // 2. REJECT cancels execution
        WorkflowExecutionResponse execReject = workflowService.startExecution(wf.getId(), null, 601L);
        MvcResult rejRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execReject.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Approve change"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long rejWaitId = objectMapper.readTree(rejRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/v1/human-waits/" + rejWaitId + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "REJECT",
                                "comment", "Not ready"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        assertThat(workflowExecutionRepository.findById(execReject.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.CANCELLED);

        // 3. TIMEOUT via scanner expires wait and cancels execution; late response -> 409
        WorkflowExecutionResponse execTimeout = workflowService.startExecution(wf.getId(), null, 601L);
        MvcResult toRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execTimeout.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Approve before deadline",
                                "timeoutSeconds", 10
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long toWaitId = objectMapper.readTree(toRes.getResponse().getContentAsString()).get("id").asLong();

        int expired = humanWaitService.expireTimedOutWaits(System.currentTimeMillis() + 60_000L, 10);
        assertThat(expired).isEqualTo(1);
        assertThat(humanWaitRepository.findById(toWaitId).orElseThrow().getStatus())
                .isEqualTo(HumanWaitStatus.TIMED_OUT);
        assertThat(workflowExecutionRepository.findById(execTimeout.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.CANCELLED);

        mockMvc.perform(post("/api/v1/human-waits/" + toWaitId + "/respond")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVE"))))
                .andExpect(status().isConflict());

        // 4. Retry resume recovery when resumeDispatchStatus == FAILED
        WorkflowExecutionResponse execRetry = workflowService.startExecution(wf.getId(), null, 601L);
        MvcResult retryCreate = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", userJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execRetry.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Approve with retry"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long retryWaitId = objectMapper.readTree(retryCreate.getResponse().getContentAsString()).get("id").asLong();

        HumanWait failedWait = humanWaitRepository.findById(retryWaitId).orElseThrow();
        failedWait.setStatus(HumanWaitStatus.APPROVED);
        failedWait.setResumeDispatchStatus(ResumeDispatchStatus.FAILED);
        failedWait.setResumeFailureReason("Simulated transient dispatch failure");
        humanWaitRepository.saveAndFlush(failedWait);

        mockMvc.perform(post("/api/v1/human-waits/" + retryWaitId + "/retry-resume")
                        .header("Authorization", userJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));
        assertThat(workflowExecutionRepository.findById(execRetry.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.RUNNING);
    }

    @Test
    void auditRegressionsIdorOracleTxPoisoningMultiWaitCascadeAndConcurrentRetry() throws Exception {
        String ownerJwt = mintJwt(701L);
        String attackerJwt = mintJwt(702L);
        Workflow wf = createSampleWorkflow(701L, "Audit Regression WF");

        // 1. Cross-tenant IDOR checks across all HITL endpoints + no IDOR oracle on manual resume
        WorkflowExecutionResponse execIdor = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult createRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execIdor.getId(),
                                "taskKey", "step1",
                                "waitType", "APPROVAL",
                                "prompt", "IDOR test wait"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long idorWaitId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // Attacker calling manual resume on owner's execution must get 404 (not 400 leaking pending wait)
        mockMvc.perform(patch("/api/v1/workflows/" + wf.getId() + "/executions/" + execIdor.getId() + "/resume")
                        .header("Authorization", attackerJwt))
                .andExpect(status().isNotFound());

        // Attacker calling respond, cancel, retry-resume on owner's wait -> 404
        mockMvc.perform(post("/api/v1/human-waits/" + idorWaitId + "/respond")
                        .header("Authorization", attackerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVE"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/human-waits/" + idorWaitId + "/cancel")
                        .header("Authorization", attackerJwt))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/human-waits/" + idorWaitId + "/retry-resume")
                        .header("Authorization", attackerJwt))
                .andExpect(status().isNotFound());

        // 2. Validation: invalid sort field -> 400 (not 500), stray signalName on APPROVAL -> 400
        mockMvc.perform(get("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .param("sort", "nonExistentField,asc"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/human-waits/" + idorWaitId + "/respond")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVE",
                                "signalName", "stray_signal"
                        ))))
                .andExpect(status().isBadRequest());

        // 3. Multi-wait execution: approving step1 keeps execution PAUSED; approving step2 resumes it
        MvcResult step2Res = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execIdor.getId(),
                                "taskKey", "step2",
                                "waitType", "SIGNAL",
                                "expectedSignalName", "deploy_ok",
                                "prompt", "Send deploy_ok signal"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long step2WaitId = objectMapper.readTree(step2Res.getResponse().getContentAsString()).get("id").asLong();

        // Stray decision on SIGNAL wait -> 400
        mockMvc.perform(post("/api/v1/human-waits/" + step2WaitId + "/respond")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVE",
                                "signalName", "deploy_ok"
                        ))))
                .andExpect(status().isBadRequest());

        // Approve step1: execution must stay PAUSED because step2 is still PENDING
        mockMvc.perform(post("/api/v1/human-waits/" + idorWaitId + "/respond")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("decision", "APPROVE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("NOT_REQUIRED"));
        assertThat(workflowExecutionRepository.findById(execIdor.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.PAUSED);

        // Signal step2: now no PENDING waits remain -> execution resumes via outbox
        mockMvc.perform(post("/api/v1/human-waits/" + step2WaitId + "/respond")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("signalName", "deploy_ok"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SIGNALLED"))
                .andExpect(jsonPath("$.resumeDispatchStatus").value("DISPATCHED"));
        assertThat(workflowExecutionRepository.findById(execIdor.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.RUNNING);

        // 4. Execution cancel cascades to PENDING human wait
        WorkflowExecutionResponse execCascade = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult cascadeWaitRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execCascade.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Wait to be cancelled by execution cancel"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long cascadeWaitId = objectMapper.readTree(cascadeWaitRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(patch("/api/v1/workflows/" + wf.getId() + "/executions/" + execCascade.getId() + "/cancel")
                        .header("Authorization", ownerJwt))
                .andExpect(status().isOk());
        assertThat(humanWaitRepository.findById(cascadeWaitId).orElseThrow().getStatus())
                .isEqualTo(HumanWaitStatus.CANCELLED);

        // 5. Explicit cancelWait endpoint + no TX poisoning when execution is already COMPLETED
        WorkflowExecutionResponse execCompletedCancel = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult cancelWaitRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execCompletedCancel.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Cancel wait on already completed execution"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long cancelWaitId = objectMapper.readTree(cancelWaitRes.getResponse().getContentAsString()).get("id").asLong();

        // Simulate execution already COMPLETED before cancelWait runs
        WorkflowExecution completedExec = workflowExecutionRepository.findById(execCompletedCancel.getId()).orElseThrow();
        completedExec.setStatus(WorkflowStatus.COMPLETED);
        workflowExecutionRepository.saveAndFlush(completedExec);

        mockMvc.perform(post("/api/v1/human-waits/" + cancelWaitId + "/cancel")
                        .header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        assertThat(humanWaitRepository.findById(cancelWaitId).orElseThrow().getStatus())
                .isEqualTo(HumanWaitStatus.CANCELLED);

        // 6. expireTimedOutWaits batch does NOT roll back when one execution is already COMPLETED
        WorkflowExecutionResponse execExpiredCompleted = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult expCompRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execExpiredCompleted.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Expiring wait on completed execution",
                                "timeoutSeconds", 10
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long expCompWaitId = objectMapper.readTree(expCompRes.getResponse().getContentAsString()).get("id").asLong();
        WorkflowExecution ecEntity = workflowExecutionRepository.findById(execExpiredCompleted.getId()).orElseThrow();
        ecEntity.setStatus(WorkflowStatus.COMPLETED);
        workflowExecutionRepository.saveAndFlush(ecEntity);

        WorkflowExecutionResponse execExpiredPaused = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult expPausedRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execExpiredPaused.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Expiring wait on paused execution",
                                "timeoutSeconds", 10
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long expPausedWaitId = objectMapper.readTree(expPausedRes.getResponse().getContentAsString()).get("id").asLong();

        int expiredCount = humanWaitService.expireTimedOutWaits(System.currentTimeMillis() + 60_000L, 10);
        assertThat(expiredCount).isEqualTo(2);
        assertThat(humanWaitRepository.findById(expCompWaitId).orElseThrow().getStatus())
                .isEqualTo(HumanWaitStatus.TIMED_OUT);
        assertThat(humanWaitRepository.findById(expPausedWaitId).orElseThrow().getStatus())
                .isEqualTo(HumanWaitStatus.TIMED_OUT);
        assertThat(workflowExecutionRepository.findById(execExpiredPaused.getId()).orElseThrow().getStatus())
                .isEqualTo(WorkflowStatus.CANCELLED);

        // 7. Concurrent retry-resume: returns [200, 409] and keeps resumeDispatchStatus == DISPATCHED
        WorkflowExecutionResponse execConcRetry = workflowService.startExecution(wf.getId(), null, 701L);
        MvcResult concRetryRes = mockMvc.perform(post("/api/v1/human-waits")
                        .header("Authorization", ownerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "workflowId", wf.getId(),
                                "executionId", execConcRetry.getId(),
                                "waitType", "APPROVAL",
                                "prompt", "Concurrent retry test"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long concRetryWaitId = objectMapper.readTree(concRetryRes.getResponse().getContentAsString()).get("id").asLong();

        HumanWait failedConcWait = humanWaitRepository.findById(concRetryWaitId).orElseThrow();
        failedConcWait.setStatus(HumanWaitStatus.APPROVED);
        failedConcWait.setResumeDispatchStatus(ResumeDispatchStatus.FAILED);
        failedConcWait.setResumeFailureReason("Simulated transient failure");
        humanWaitRepository.saveAndFlush(failedConcWait);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> retryCall = () -> mockMvc.perform(post("/api/v1/human-waits/" + concRetryWaitId + "/retry-resume")
                            .header("Authorization", ownerJwt))
                    .andReturn().getResponse().getStatus();
            Future<Integer> f1 = pool.submit(retryCall);
            Future<Integer> f2 = pool.submit(retryCall);
            assertThat(List.of(f1.get(), f2.get())).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        HumanWait afterConcRetry = humanWaitRepository.findById(concRetryWaitId).orElseThrow();
        assertThat(afterConcRetry.getResumeDispatchStatus()).isEqualTo(ResumeDispatchStatus.DISPATCHED);
        assertThat(afterConcRetry.getResumeFailureReason()).isNull();
    }
}
