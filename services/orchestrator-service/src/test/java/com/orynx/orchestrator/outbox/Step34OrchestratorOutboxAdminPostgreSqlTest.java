package com.orynx.orchestrator.outbox;

import com.orynx.orchestrator.common.exception.GlobalExceptionHandler;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContextFilter;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Step 34 Audit Remediation (AUD-002 / AUD-003):
 * Real PostgreSQL 17 Testcontainers integration test exercising UserContextFilter,
 * OrchestratorOutboxAdminController, OrchestratorOutboxAdminService, JpaSpecificationExecutor,
 * OutboxReplayService (FOR UPDATE locking & audit persistence), and GlobalExceptionHandler.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "spring.jpa.show-sql=false",
        "orynx.jwt.revocation.enabled=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
        OutboxProperties.class,
        OutboxReplayService.class,
        OrchestratorOutboxAdminService.class,
        OrchestratorJwtService.class,
        UserContextFilter.class,
        OrchestratorOutboxAdminController.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step34OrchestratorOutboxAdminPostgreSqlTest {

    private static final java.security.KeyPair KEY_PAIR = generateRsa();
    private static TimeZone previousTimeZone;

    private static java.security.KeyPair generateRsa() {
        try {
            java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step34_orch_test")
            .withUsername("orynx")
            .withPassword("orynx");

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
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
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> pubPem);
        registry.add("orynx.jwt.public-key-kid", () -> "orynx-key-1");
    }

    @Autowired
    private OrchestratorOutboxRepository outboxRepository;

    @Autowired
    private OrchestratorOutboxAdminController controller;

    @Autowired
    private UserContextFilter userContextFilter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM orchestrator_outbox_events");
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(userContextFilter)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void userContextFilter_failsClosedWith401WhenSecretBlank() throws Exception {
        UserContextFilter blankSecretFilter = new UserContextFilter(new OrchestratorJwtService(null, null));
        MockMvc blankMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(blankSecretFilter)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        String adminTok = signToken(1L, "ops@orynx.local", "ADMIN", 60_000L);
        blankMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void endToEndPostgreSql_filterSecurityPayloadProtectionConcurrentReplayAndAudit() throws Exception {
        Instant now = Instant.now();
        outboxRepository.saveAndFlush(OrchestratorOutboxEvent.builder()
                .eventId("orch-dlq-1")
                .aggregateType("WORKFLOW")
                .aggregateId("7001")
                .eventType("WorkflowExecutionRequestEvent")
                .topic("workflow-execution")
                .partitionKey("7001")
                .payloadJson("{\"secret\":\"ORCH_TOP_SECRET\"}")
                .headersJson("{\"Authorization\":\"Bearer orch-secret-hdr\"}")
                .status(OutboxEventStatus.DEAD_LETTERED)
                .attemptCount(10)
                .maxAttempts(10)
                .replayCount(0)
                .lastError("Broker error with Bearer leakedToken55555")
                .nextAttemptAt(now)
                .createdAt(now.minusSeconds(30))
                .updatedAt(now.minusSeconds(10))
                .build());

        outboxRepository.saveAndFlush(OrchestratorOutboxEvent.builder()
                .eventId("orch-pending-2")
                .aggregateType("WORKFLOW")
                .aggregateId("7002")
                .eventType("WorkflowCancelledEvent")
                .topic("workflow-cancelled")
                .partitionKey("7002")
                .payloadJson("{\"workflowId\":7002}")
                .status(OutboxEventStatus.PENDING)
                .attemptCount(0)
                .maxAttempts(10)
                .replayCount(0)
                .nextAttemptAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build());

        // 1. Real UserContextFilter + Controller RBAC enforcement
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary"))
                .andExpect(status().isUnauthorized());

        String userTok = signToken(2L, "user@orynx.local", "USER", 60_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok)
                        .header("X-Role", "ADMIN"))
                .andExpect(status().isForbidden());

        // Spoofed X-User-Id mismatching JWT -> rejected 401 by UserContextFilter
        String adminTok = signToken(10L, "admin@orynx.local", "ADMIN", 60_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .header("X-User-Id", "999"))
                .andExpect(status().isUnauthorized());

        // 2. Summary
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("orchestrator-service"))
                .andExpect(jsonPath("$.deadLetteredCount").value(1))
                .andExpect(jsonPath("$.pendingCount").value(1));

        // 3. Real PostgreSQL JpaSpecificationExecutor filtering + bounded size 100 + redaction
        String eventsJson = mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/events")
                        .param("status", "DEAD_LETTERED")
                        .param("topic", "workflow-execution")
                        .param("aggregateId", "7001")
                        .param("size", "500")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].eventId").value("orch-dlq-1"))
                .andExpect(jsonPath("$.content[0].payloadJson").doesNotExist())
                .andExpect(jsonPath("$.content[0].headersJson").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(eventsJson).doesNotContain("ORCH_TOP_SECRET");
        assertThat(eventsJson).doesNotContain("leakedToken55555");

        // 4. Malformed JSON, non-numeric page, 404, 409 (AUD-003)
        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/orch-dlq-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed request body"));

        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/events")
                        .param("page", "abc")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid parameter value for 'page'"));

        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/no-such-evt/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/orch-pending-2/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isConflict());

        // 5. Concurrent 2-thread replay on real PostgreSQL 17 -> exact [200, 409]
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        Callable<Integer> call = () -> {
            gate.await(5, TimeUnit.SECONDS);
            return mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/orch-dlq-1/replay")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"Kafka recovered\",\"initiatedBy\":\"spoofed\"}"))
                    .andReturn().getResponse().getStatus();
        };
        Future<Integer> f1 = pool.submit(call);
        Future<Integer> f2 = pool.submit(call);
        gate.countDown();
        List<Integer> statuses = List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);

        // 6. Immutable replay audit reflects verified JWT principal
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/events/orch-dlq-1/replay-audit")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].initiatedBy").value("admin:10:admin@orynx.local"))
                .andExpect(jsonPath("$[0].replaySequence").value(1))
                .andExpect(jsonPath("$[0].resultingStatus").value("PENDING"));
    }

    private String signToken(Long userId, String email, String role, long ttlMs) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(java.util.UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", userId)
                .claim("role", role)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + ttlMs))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }
}
