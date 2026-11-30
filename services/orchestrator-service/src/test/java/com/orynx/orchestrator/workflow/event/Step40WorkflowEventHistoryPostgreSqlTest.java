package com.orynx.orchestrator.workflow.event;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 40: PostgreSQL 17 Testcontainers integration test verifying:
 * - Flyway V3 migration + Hibernate ddl-auto=validate parity
 * - Append-only immutability trigger on execution_events
 * - Idempotent event_id unique constraint
 * - Filtered, cursor-paginated timeline query & strict workflow ownership isolation
 */
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step40WorkflowEventHistoryPostgreSqlTest {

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
            .withDatabaseName("orynx_orch_step40")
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
    private WorkflowRepository workflowRepository;

    @Autowired
    private ExecutionEventRepository executionEventRepository;

    @Autowired
    private WorkflowEventRecorder workflowEventRecorder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @AfterEach
    void tearDown() {
        UserContext.clear();
        executionEventRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    private String generateToken(long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setSubject("tenant-" + userId + "@orynx.test")
                .claim("userId", userId)
                .claim("tokenType", "USER")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600000L))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void executionEventsAreAppendOnlyIdempotentFilteredCursorPaginatedAndUserIsolated() throws Exception {
        Workflow wf1 = workflowRepository.save(Workflow.builder()
                .name("step40-wf-1")
                .status(WorkflowStatus.RUNNING)
                .userId(101L)
                .build());
        Workflow wf2 = workflowRepository.save(Workflow.builder()
                .name("step40-wf-2")
                .status(WorkflowStatus.CREATED)
                .userId(202L)
                .build());

        ExecutionEvent e1 = workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step40-evt-1")
                .workflowId(wf1.getId())
                .eventType("WORKFLOW_CREATED")
                .eventCategory("WORKFLOW")
                .sourceService("orchestrator-service")
                .actorType("USER")
                .actorId("101")
                .newState("CREATED")
                .outcome("SUCCESS")
                .timestamp(1000L)
                .build());

        // Duplicate eventId inside an active SQL transaction does NOT abort PostgreSQL (no 25P02)
        Boolean txCompletedCleanly = transactionTemplate.execute(status -> {
            ExecutionEvent second = workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                    .eventId("step40-evt-1")
                    .workflowId(wf1.getId())
                    .eventType("WORKFLOW_CREATED")
                    .eventCategory("WORKFLOW")
                    .outcome("SUCCESS")
                    .timestamp(1000L)
                    .build());
            assertThat(second).isNull();
            // Subsequent SQL in the same transaction must succeed
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM execution_events WHERE workflow_id = ?",
                    Integer.class,
                    wf1.getId()
            );
            assertThat(count).isEqualTo(1);
            return true;
        });
        assertThat(txCompletedCleanly).isTrue();

        // Timestamp collision tie-breaking: two events with identical timestamp=2000L
        workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step40-evt-2a")
                .workflowId(wf1.getId())
                .taskId(11L)
                .executionId(55L)
                .taskName("fetch-data")
                .eventType("TASK_STARTED")
                .eventCategory("TASK")
                .sourceService("execution-service")
                .actorType("SERVICE")
                .actorId("execution-service")
                .previousState("PENDING")
                .newState("RUNNING")
                .outcome("INFO")
                .attemptNumber(1)
                .timestamp(2000L)
                .build());

        workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step40-evt-2")
                .workflowId(wf1.getId())
                .taskId(11L)
                .executionId(55L)
                .taskName("fetch-data")
                .eventType("TASK_FAILED")
                .eventCategory("TASK")
                .sourceService("execution-service")
                .actorType("SERVICE")
                .actorId("execution-service")
                .previousState("RUNNING")
                .newState("FAILED")
                .outcome("FAILURE")
                .attemptNumber(1)
                .errorCode("HTTP_503")
                .message("upstream timeout")
                .timestamp(2000L)
                .build());

        workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step40-evt-3")
                .workflowId(wf1.getId())
                .taskId(11L)
                .executionId(56L)
                .taskName("fetch-data")
                .eventType("TASK_COMPLETED")
                .eventCategory("TASK")
                .sourceService("execution-service")
                .actorType("SERVICE")
                .actorId("execution-service")
                .previousState("RUNNING")
                .newState("COMPLETED")
                .outcome("SUCCESS")
                .attemptNumber(2)
                .timestamp(3000L)
                .build());

        // Append-only trigger blocks UPDATE on execution_events
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE execution_events SET outcome = 'TAMPERED' WHERE id = ?",
                e1.getId()
        )).hasMessageContaining("append-only");

        String ownerToken = generateToken(101L);
        String otherToken = generateToken(202L);

        // Page 1 (size=2) returns newest 2 events + cursor
        String page1Body = mockMvc.perform(get("/api/v1/timeline/" + wf1.getId() + "/events")
                        .param("size", "2")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].eventType").value("TASK_COMPLETED"))
                .andExpect(jsonPath("$.content[1].eventType").value("TASK_FAILED"))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andReturn()
                .getResponse()
                .getContentAsString();

        // Filter by category=TASK & outcome=FAILURE
        mockMvc.perform(get("/api/v1/timeline/" + wf1.getId() + "/events")
                        .param("category", "TASK")
                        .param("outcome", "FAILURE")
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].eventType").value("TASK_FAILED"))
                .andExpect(jsonPath("$.content[0].errorCode").value("HTTP_503"))
                .andExpect(jsonPath("$.hasMore").value(false));

        // Cross-user IDOR attempt fails closed without leaking existence
        mockMvc.perform(get("/api/v1/timeline/" + wf1.getId() + "/events")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isNotFound());

        // Owner of wf2 can query wf2 (empty)
        mockMvc.perform(get("/api/v1/timeline/" + wf2.getId() + "/events")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(0)));
        assertThat(page1Body).contains("nextCursorTs");
    }
}
