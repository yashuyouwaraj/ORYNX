package com.orynx.orchestrator.common.observability;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
        "orynx.legacy-migrations.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step41ObservabilityPostgreSqlTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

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
            .withDatabaseName("orynx_orch_step41")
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
    void traceCorrelationAndOverviewEnforceOwnershipAndW3cTraceparentPropagation() throws Exception {
        Workflow wf1 = workflowRepository.save(Workflow.builder()
                .name("step41-wf-1")
                .status(WorkflowStatus.RUNNING)
                .userId(101L)
                .build());
        workflowRepository.save(Workflow.builder()
                .name("step41-wf-2")
                .status(WorkflowStatus.COMPLETED)
                .userId(202L)
                .build());

        workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step41-evt-1")
                .workflowId(wf1.getId())
                .executionId(10L)
                .eventType("WORKFLOW_STARTED")
                .eventCategory("WORKFLOW")
                .sourceService("orchestrator-service")
                .outcome("INFO")
                .traceId(TRACE_ID)
                .spanId(SPAN_ID)
                .timestamp(1000L)
                .build());

        workflowEventRecorder.record(WorkflowEventRecorder.RecordRequest.builder()
                .eventId("step41-evt-2")
                .workflowId(wf1.getId())
                .executionId(10L)
                .taskId(50L)
                .eventType("TASK_COMPLETED")
                .eventCategory("TASK")
                .sourceService("execution-service")
                .outcome("SUCCESS")
                .traceId(TRACE_ID)
                .spanId("1111222233334444")
                .timestamp(1300L)
                .build());

        String ownerToken = generateToken(101L);
        String otherToken = generateToken(202L);

        // Overview is user-scoped and propagates W3C traceparent -> X-Trace-Id
        mockMvc.perform(get("/api/v1/observability/overview")
                        .header("Authorization", "Bearer " + ownerToken)
                        .header("traceparent", "00-" + TRACE_ID + "-" + SPAN_ID + "-01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Trace-Id", TRACE_ID))
                .andExpect(jsonPath("$.totalWorkflows").value(1))
                .andExpect(jsonPath("$.tracedEvents").value(2))
                .andExpect(jsonPath("$.services", hasSize(7)))
                .andExpect(jsonPath("$.services[5].name").value("memory-service"))
                .andExpect(jsonPath("$.services[5].statusSource").value("STATIC_INVENTORY"))
                .andExpect(jsonPath("$.services[5].liveHealthChecked").value(false))
                .andExpect(jsonPath("$.services[6].name").value("realtime-service"))
                .andExpect(jsonPath("$.services[6].statusSource").value("STATIC_INVENTORY"))
                .andExpect(jsonPath("$.services[6].liveHealthChecked").value(false));

        // Trace correlation returns ordered events for owner
        mockMvc.perform(get("/api/v1/observability/traces/" + TRACE_ID)
                        .header("Authorization", "Bearer " + ownerToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value(TRACE_ID))
                .andExpect(jsonPath("$.eventCount").value(2))
                .andExpect(jsonPath("$.durationMs").value(300))
                .andExpect(jsonPath("$.servicesInvolved", hasSize(2)))
                .andExpect(jsonPath("$.correlatedEvents[0].eventType").value("WORKFLOW_STARTED"))
                .andExpect(jsonPath("$.correlatedEvents[1].eventType").value("TASK_COMPLETED"));

        // Cross-user IDOR isolation: user 202 sees 0 events for user 101's traceId
        mockMvc.perform(get("/api/v1/observability/traces/" + TRACE_ID)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventCount").value(0))
                .andExpect(jsonPath("$.correlatedEvents", hasSize(0)));

        // Unauthenticated fails closed
        mockMvc.perform(get("/api/v1/observability/traces/" + TRACE_ID))
                .andExpect(status().isUnauthorized());
    }
}
