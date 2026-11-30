package com.orynx.execution.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.coordination.ExecutionCoordinationStatus;
import com.orynx.execution.coordination.WorkflowExecutionCoordination;
import com.orynx.execution.coordination.WorkflowExecutionCoordinationRepository;
import com.orynx.execution.event.dto.TaskCompletedEvent;
import com.orynx.execution.event.dto.WorkflowCompletedEvent;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_execution",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.jpa.hibernate.ddl-auto=validate",
        "orynx.execution.outbox.relay-enabled=false",
        "orynx.execution.outbox.cleanup.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.jwt.revocation.enabled=false",
        "management.health.redis.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step34ExecutionOutboxAdminPostgreSqlTest {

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
            .withDatabaseName("orynx_step34_exec_test")
            .withUsername("orynx")
            .withPassword("orynx");

    @BeforeAll
    static void preMigrateOrchestrator() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Path orchMigrationDir = Path.of("..").toAbsolutePath().normalize()
                .resolve("orchestrator-service/src/main/resources/db/migration");
        Flyway.configure()
                .dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + orchMigrationDir)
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
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> pubPem);
        registry.add("orynx.jwt.public-key-kid", () -> "orynx-key-1");
    }

    @MockBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ExecutionOutboxWriter outboxWriter;

    @Autowired
    private ExecutionOutboxStore outboxStore;

    @Autowired
    private ExecutionOutboxRepository outboxRepository;

    @Autowired
    private ExecutionOutboxProperties outboxProperties;

    @Autowired
    private WorkflowExecutionCoordinationRepository coordinationRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("DELETE FROM execution_outbox_replay_audit");
        jdbcTemplate.execute("DELETE FROM execution_outbox_events");
        jdbcTemplate.execute("DELETE FROM workflow_task_checkpoints");
        jdbcTemplate.execute("DELETE FROM workflow_execution_coordination");
        reset(kafkaTemplate);
    }

    @Test
    void jwtVerifier_failsClosedWhenSecretBlankOrInvalidAndEnforcesAdminRole() {
        ExecutionAdminJwtVerifier unconfigured = new ExecutionAdminJwtVerifier((ExecutionJwksKeyResolver) null, null);
        String adminTok = signToken(1L, "ops@orynx.local", "ADMIN", 60_000L);
        assertThatThrownBy(() -> unconfigured.requireAdminPrincipal("Bearer " + adminTok))
                .isInstanceOf(ExecutionOutboxAdminExceptions.UnauthorizedException.class);

        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        ExecutionAdminJwtVerifier verifier = new ExecutionAdminJwtVerifier(
                new ExecutionJwksKeyResolver(null, "localhost", 300, 10, pubPem, "orynx-key-1", null),
                null
        );
        String userTok = signToken(2L, "u@orynx.local", "USER", 60_000L);
        assertThatThrownBy(() -> verifier.requireAdminPrincipal("Bearer " + userTok))
                .isInstanceOf(ExecutionOutboxAdminExceptions.ForbiddenException.class);
    }

    @Test
    void adminEndpoints_enforce401And403AndProtectPayloads() throws Exception {
        mockMvc.perform(get("/api/v1/admin/outbox/execution/summary"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer bad.token.value"))
                .andExpect(status().isUnauthorized());

        String expired = signToken(1L, "ops@orynx.local", "ADMIN", -10_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expired))
                .andExpect(status().isUnauthorized());

        String userTok = signToken(2L, "user@orynx.local", "USER", 60_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userTok)
                        .header("X-Role", "ADMIN"))
                .andExpect(status().isForbidden());
    }

    @Test
    @SuppressWarnings("unchecked")
    void endToEndPostgreSql_summaryInspectReplayUnblocksSequenceAndConcurrentReplay() throws Exception {
        long wfId = 5001L;
        Instant now = Instant.now();
        coordinationRepository.saveAndFlush(WorkflowExecutionCoordination.builder()
                .workflowId(wfId).workflowName("wf-5001").status(ExecutionCoordinationStatus.RUNNING)
                .instanceId("w1").acquiredAt(now).updatedAt(now).leaseExpiresAt(now.plusSeconds(60))
                .generation(1L).recoveryAttempts(0).build());

        // Enqueue seq=1 (DEAD_LETTERED with secret in last_error) and seq=2 (PENDING blocked behind seq=1)
        ExecutionOutboxEvent seq1 = transactionTemplate.execute(s -> outboxWriter.enqueue(
                ExecutionOutboxSpec.forTaskCompleted(TaskCompletedEvent.builder()
                        .workflowId(wfId).taskKey("t1").success(true).outputJson("{\"secret\":\"TOP_SECRET_DATA\"}")
                        .eventId("exec-dlq-1").build())));
        transactionTemplate.executeWithoutResult(s -> outboxWriter.enqueue(
                ExecutionOutboxSpec.forWorkflowCompleted(WorkflowCompletedEvent.builder()
                        .workflowId(wfId).success(true).eventId("exec-blocked-2").build())));

        jdbcTemplate.update(
                "UPDATE execution_outbox_events SET status = 'DEAD_LETTERED', attempt_count = 10, last_error = 'Failed with Bearer mySecretToken99999' WHERE id = ?",
                seq1.getId());

        String adminTok = signToken(10L, "admin@orynx.local", "ADMIN", 60_000L);

        // 1. Summary
        mockMvc.perform(get("/api/v1/admin/outbox/execution/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("execution-service"))
                .andExpect(jsonPath("$.deadLetteredCount").value(1))
                .andExpect(jsonPath("$.pendingCount").value(1))
                .andExpect(jsonPath("$.drainMode").value(false));

        // 2. Paginated filtered inspection omits payloadJson and redacts lastError
        String eventsJson = mockMvc.perform(get("/api/v1/admin/outbox/execution/events")
                        .param("status", "DEAD_LETTERED")
                        .param("aggregateId", "5001")
                        .param("size", "500")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.content[0].eventId").value("exec-dlq-1"))
                .andExpect(jsonPath("$.content[0].aggregateSequence").value(1))
                .andExpect(jsonPath("$.content[0].payloadJson").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(eventsJson).doesNotContain("TOP_SECRET_DATA");
        assertThat(eventsJson).doesNotContain("mySecretToken99999");

        // 3. Unknown event -> 404; non-DEAD_LETTERED -> 409; blank reason -> 400
        mockMvc.perform(post("/api/v1/admin/outbox/execution/events/nonexistent/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/admin/outbox/execution/events/exec-blocked-2/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/v1/admin/outbox/execution/events/exec-dlq-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // Malformed JSON and non-numeric query parameter -> 400 (AUD-003)
        mockMvc.perform(post("/api/v1/admin/outbox/execution/events/exec-dlq-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{malformed-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed request body"));

        mockMvc.perform(get("/api/v1/admin/outbox/execution/events")
                        .param("page", "not-a-number")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid parameter value for 'page'"));

        // 4. Concurrent replay: 2 threads race on exec-dlq-1 -> exactly 1 succeeds (200), 1 gets Conflict (409)!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch gate = new CountDownLatch(1);
        Callable<Integer> replayCall = () -> {
            gate.await(5, TimeUnit.SECONDS);
            return mockMvc.perform(post("/api/v1/admin/outbox/execution/events/exec-dlq-1/replay")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"Kafka recovered\",\"initiatedBy\":\"spoofed\"}"))
                    .andReturn().getResponse().getStatus();
        };
        Future<Integer> f1 = pool.submit(replayCall);
        Future<Integer> f2 = pool.submit(replayCall);
        gate.countDown();
        List<Integer> statuses = List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);

        // 5. Audit history reflects JWT-derived principal (NOT spoofed)
        mockMvc.perform(get("/api/v1/admin/outbox/execution/events/exec-dlq-1/replay-audit")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].initiatedBy").value("admin:10:admin@orynx.local"))
                .andExpect(jsonPath("$[0].replaySequence").value(1));

        // 6. Relay now publishes seq=1 and unblocks seq=2!
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)));
        ExecutionOutboxProperties relayProps = new ExecutionOutboxProperties();
        ExecutionOutboxRelay relay = new ExecutionOutboxRelay(
                outboxStore, kafkaTemplate, relayProps, objectMapper, null, Clock.systemUTC(), "step34-relay");
        assertThat(relay.pollAndDispatch()).isEqualTo(1); // seq=1 published
        assertThat(relay.pollAndDispatch()).isEqualTo(1); // seq=2 unblocked & published!
        assertThat(outboxRepository.findByEventId("exec-blocked-2").orElseThrow().getStatus())
                .isEqualTo(ExecutionOutboxStatus.PUBLISHED);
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
