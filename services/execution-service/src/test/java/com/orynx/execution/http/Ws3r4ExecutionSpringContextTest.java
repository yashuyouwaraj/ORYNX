package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.secrets.AesGcmSecretCipher;
import com.orynx.execution.secrets.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WS-3R.4-B: Full execution-service Spring Boot ApplicationContext verification.
 * Boots the real execution-service with PostgreSQL 17 (Flyway orchestrator V1..V27 + execution V1..V4,
 * hibernate.ddl-auto=validate) and proves real bean wiring of HttpCallTaskHandler,
 * OrchestratorHttpGovernanceClient, HttpExecutionProperties, SecretResolver, AesGcmSecretCipher,
 * ExecutionMetrics, and /actuator/health/readiness.
 */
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
        "management.health.redis.enabled=false",
        "orynx.execution.http.governance-enabled=true",
        "orynx.execution.http.allowed-ports=1-65535",
        "orynx.internal.service-auth-token=ws3r4-exec-spring-token"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Ws3r4ExecutionSpringContextTest {

    private static TimeZone previousTimeZone;
    private static HttpServer mockOrch;
    private static HttpServer mockProvider;
    private static final AtomicInteger orchStatus = new AtomicInteger(503);
    private static final AtomicReference<String> orchBody = new AtomicReference<>("{\"authorized\":false}");
    private static final AtomicInteger providerHits = new AtomicInteger();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_ws3r4_exec_test")
            .withUsername("orynx")
            .withPassword("orynx");

    @BeforeAll
    static void setUpInfra() throws Exception {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        DriverManagerDataSource ds = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Path orchMig = Path.of("..").toAbsolutePath().normalize()
                .resolve("orchestrator-service/src/main/resources/db/migration");
        Flyway.configure().dataSource(ds)
                .table("flyway_schema_history_orchestrator")
                .locations("filesystem:" + orchMig)
                .baselineOnMigrate(true).baselineVersion("0").validateOnMigrate(true).load().migrate();

        mockOrch = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mockOrch.createContext("/api/v1/internal/http-governance/authorize", ex -> {
            byte[] resp = orchBody.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(orchStatus.get(), resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        mockOrch.start();

        mockProvider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mockProvider.createContext("/ping", ex -> {
            providerHits.incrementAndGet();
            byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        });
        mockProvider.start();
    }

    @AfterAll
    static void tearDownInfra() {
        if (mockOrch != null) mockOrch.stop(0);
        if (mockProvider != null) mockProvider.stop(0);
        if (previousTimeZone != null) TimeZone.setDefault(previousTimeZone);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("orynx.orchestrator.base-url", () -> "http://127.0.0.1:" + mockOrch.getAddress().getPort());
    }

    @Autowired private ApplicationContext appCtx;
    @Autowired private MockMvc mockMvc;
    @Autowired private HttpCallTaskHandler httpCallTaskHandler;
    @Autowired private HttpGovernanceClient governanceClient;
    @Autowired private HttpExecutionProperties httpProperties;

    @Test
    void fullExecutionSpringContextWiresGovernanceBeansAndEnforcesFailClosedBeforeDispatch() throws Exception {
        // Readiness UP
        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());

        // Real Spring beans wired
        assertThat(governanceClient).isInstanceOf(OrchestratorHttpGovernanceClient.class);
        assertThat(httpProperties.isGovernanceEnabled()).isTrue();
        assertThat(appCtx.getBean(SecretResolver.class)).isNotNull();
        assertThat(appCtx.getBean(AesGcmSecretCipher.class)).isNotNull();
        assertThat(appCtx.getBean(ExecutionMetrics.class)).isNotNull();

        // Override only SSRF loopback check for local mock provider; keep real wired governanceClient!
        HttpCallTaskHandler loopbackHandler = new HttpCallTaskHandler(
                new SsrfProtectionValidator(httpProperties) {
                    @Override
                    public ValidatedTarget validateUrl(String rawUrl) {
                        URI u = URI.create(rawUrl);
                        return new ValidatedTarget(u, u.getHost(), u.getPort(),
                                InetAddress.getLoopbackAddress(), false);
                    }
                },
                httpProperties,
                appCtx.getBean(SecretResolver.class)
        );
        loopbackHandler.setGovernanceClient(governanceClient);
        loopbackHandler.setExecutionMetrics(appCtx.getBean(ExecutionMetrics.class));

        TaskHandlerContext ctx = TaskHandlerContext.builder()
                .workflowId(1L).runExecutionId(1L).userId(7L).generation(1L)
                .taskKey("ctx-call").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("url", "http://127.0.0.1:" + mockProvider.getAddress().getPort() + "/ping", "method", "POST"))
                .build();

        // 1. Real bean fails closed on orchestrator 503
        orchStatus.set(503);
        orchBody.set("{\"authorized\":false,\"decision\":\"DENY_GOVERNANCE_ERROR\"}");
        TaskHandlerResult r503 = loopbackHandler.execute(ctx);
        assertThat(r503.isSuccess()).isFalse();
        assertThat(r503.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();

        // 2. Real bean pauses on 202 APPROVAL_REQUIRED
        orchStatus.set(202);
        orchBody.set("{\"authorized\":false,\"approvalRequired\":true,\"decision\":\"APPROVAL_REQUIRED\",\"safeSummary\":\"Approve POST\"}");
        TaskHandlerResult r202 = loopbackHandler.execute(ctx);
        assertThat(r202.isPauseRequested()).isTrue();
        assertThat(providerHits.get()).isZero();

        // 3. Real bean dispatches exactly once on 200 AUTHORIZED
        orchStatus.set(200);
        orchBody.set("{\"authorized\":true,\"decision\":\"AUTHORIZED\",\"actionHash\":\"hash-ctx\",\"policyVersion\":1}");
        TaskHandlerResult r200 = loopbackHandler.execute(ctx);
        assertThat(r200.isSuccess()).isTrue();
        assertThat(providerHits.get()).isEqualTo(1);
    }
}
