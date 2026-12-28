package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.secrets.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 15, unit = TimeUnit.SECONDS)
class Ws3rRuntimeGovernanceTest {

    private static final String SERVICE_TOKEN = "unit-test-internal-service-token-ws3r";
    private static final String SECRET_PLAINTEXT = "super-secret-value-never-send-to-orchestrator";

    private HttpServer mockOrchestrator;
    private String orchestratorBaseUrl;
    private final AtomicInteger govHits = new AtomicInteger();
    private final AtomicReference<String> lastGovBody = new AtomicReference<>();
    private final AtomicReference<String> lastGovAuth = new AtomicReference<>();
    private final AtomicReference<String> lastGovUser = new AtomicReference<>();
    private final AtomicInteger govStatus = new AtomicInteger(200);
    private final AtomicReference<String> govResponseJson = new AtomicReference<>("{}");

    private final AtomicInteger providerHits = new AtomicInteger();
    private final AtomicInteger secretLookups = new AtomicInteger();
    private SimpleMeterRegistry meterRegistry;
    private ExecutionMetrics metrics;

    @BeforeEach
    void setUp() throws IOException {
        govHits.set(0);
        providerHits.set(0);
        secretLookups.set(0);
        lastGovBody.set(null);
        lastGovAuth.set(null);
        lastGovUser.set(null);

        mockOrchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockOrchestrator.createContext("/api/v1/internal/http-governance/authorize", exchange -> {
            govHits.incrementAndGet();
            lastGovAuth.set(exchange.getRequestHeaders().getFirst("X-Service-Auth"));
            lastGovUser.set(exchange.getRequestHeaders().getFirst("X-User-Id"));
            lastGovBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = govResponseJson.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(govStatus.get(), resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        mockOrchestrator.start();
        orchestratorBaseUrl = "http://127.0.0.1:" + mockOrchestrator.getAddress().getPort();

        meterRegistry = new SimpleMeterRegistry();
        metrics = new ExecutionMetrics(meterRegistry);
    }

    @AfterEach
    void tearDown() {
        if (mockOrchestrator != null) {
            mockOrchestrator.stop(0);
        }
    }

    private SsrfProtectionValidator mockValidator(HttpExecutionProperties props) {
        return new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUrl(String rawUrl) {
                URI u = URI.create(rawUrl);
                return new ValidatedTarget(u, u.getHost(), u.getPort() > 0 ? u.getPort() : 80,
                        InetAddress.getLoopbackAddress(), "https".equalsIgnoreCase(u.getScheme()));
            }
        };
    }

    private HttpCallTaskHandler newHandler(HttpGovernanceClient client, boolean govEnabled, IOException readErr) {
        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setGovernanceEnabled(govEnabled);
        props.setGovernanceTimeoutMs(2_000);
        SecretResolver resolver = (userId, key) -> {
            secretLookups.incrementAndGet();
            return "API_KEY".equals(key) ? Optional.of(SECRET_PLAINTEXT) : Optional.empty();
        };
        HttpCallTaskHandler.SocketConnector connector = new HttpCallTaskHandler.SocketConnector() {
            @Override
            public Socket createPlainSocket() {
                return new Socket() {
                    @Override
                    public void connect(SocketAddress endpoint, int timeout) {
                        providerHits.incrementAndGet();
                    }

                    @Override
                    public void setSoTimeout(int timeout) {
                    }

                    @Override
                    public OutputStream getOutputStream() {
                        return OutputStream.nullOutputStream();
                    }

                    @Override
                    public InputStream getInputStream() throws IOException {
                        if (readErr != null) {
                            throw readErr;
                        }
                        String raw = "HTTP/1.1 200 OK\r\nContent-Length: 11\r\n\r\n{\"ok\":true}";
                        return new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8));
                    }
                };
            }

            @Override
            public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) {
                throw new UnsupportedOperationException();
            }
        };
        HttpCallTaskHandler handler = new HttpCallTaskHandler(mockValidator(props), props, resolver, connector, null);
        handler.setExecutionMetrics(metrics);
        handler.setGovernanceClient(client);
        return handler;
    }

    private TaskHandlerContext baseContext(Map<String, Object> extraCfg) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("url", "http://api.trusted.mock/v1/orders");
        cfg.put("method", "POST");
        cfg.put("orgKey", "acme");
        cfg.put("missionId", 5L);
        cfg.put("headers", Map.of("Authorization", "Bearer {{secret:API_KEY}}"));
        cfg.put("body", "{\"token\":\"{{secret:API_KEY}}\",\"amount\":42}");
        cfg.putAll(extraCfg);
        return TaskHandlerContext.builder()
                .workflowId(50L)
                .runExecutionId(100L)
                .userId(7L)
                .generation(2L)
                .taskKey("call-1")
                .taskType("HTTP_CALL")
                .timeoutMs(5_000L)
                .config(cfg)
                .build();
    }

    @Test
    void approvalRequiredPausesWithoutSecretDecryptionOrProviderDispatch() throws Exception {
        govStatus.set(202);
        govResponseJson.set("""
                {
                  "authorized": false,
                  "approvalRequired": true,
                  "decision": "APPROVAL_REQUIRED",
                  "actionHash": "hash-123",
                  "policyVersion": 3,
                  "safeSummary": "POST https://api.trusted.mock/v1/orders"
                }
                """);

        HttpExecutionProperties props = new HttpExecutionProperties();
        OrchestratorHttpGovernanceClient client =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, SERVICE_TOKEN, props);
        HttpCallTaskHandler handler = newHandler(client, true, null);

        TaskHandlerResult res = handler.execute(baseContext(Map.of()));

        assertThat(res.isPauseRequested()).isTrue();
        assertThat(res.getHumanWaitSpec()).isNotNull();
        assertThat(res.getHumanWaitSpec().getWaitType()).isEqualTo("APPROVAL");
        assertThat(res.getHumanWaitSpec().getTaskKey()).isEqualTo("call-1");
        assertThat(res.getHumanWaitSpec().getPrompt()).contains("POST");
        assertThat(govHits.get()).isEqualTo(1);
        assertThat(secretLookups.get()).isZero();
        assertThat(providerHits.get()).isZero();
        assertThat(lastGovAuth.get()).isEqualTo(SERVICE_TOKEN);
        assertThat(lastGovUser.get()).isEqualTo("7");
        assertThat(lastGovBody.get()).contains("API_KEY");
        assertThat(lastGovBody.get()).doesNotContain(SECRET_PLAINTEXT);
        assertThat(lastGovBody.get()).doesNotContain("Authorization");
        assertThat(meterRegistry.get("orynx.dag.http.governance").tag("outcome", "APPROVAL_REQUIRED").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void authorizedDispatchesOnceAndNeverLeaksPlaintextSecretsToOrchestrator() throws Exception {
        govStatus.set(200);
        govResponseJson.set("""
                {
                  "authorized": true,
                  "approvalRequired": false,
                  "decision": "AUTHORIZED",
                  "actionHash": "hash-ok",
                  "policyVersion": 3,
                  "consumedWaitId": 77
                }
                """);

        HttpExecutionProperties props = new HttpExecutionProperties();
        OrchestratorHttpGovernanceClient client =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, SERVICE_TOKEN, props);
        HttpCallTaskHandler handler = newHandler(client, true, null);

        TaskHandlerResult res = handler.execute(baseContext(Map.of("approvalWaitId", 77L)));

        assertThat(res.isSuccess()).isTrue();
        assertThat(govHits.get()).isEqualTo(1);
        assertThat(providerHits.get()).isEqualTo(1);
        assertThat(secretLookups.get()).isEqualTo(2);
        assertThat(lastGovBody.get()).doesNotContain(SECRET_PLAINTEXT);
        assertThat(lastGovBody.get()).contains("\"secretRefs\":[\"API_KEY\"]");
        assertThat(meterRegistry.get("orynx.dag.http.governance").tag("outcome", "AUTHORIZED").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void failsClosedOnMissingTokenOrchestrator500UnreachableAndPolicyDeny() throws Exception {
        // 1. Missing service auth token
        HttpExecutionProperties props = new HttpExecutionProperties();
        OrchestratorHttpGovernanceClient noTokenClient =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, "", props);
        TaskHandlerResult noTok = newHandler(noTokenClient, true, null).execute(baseContext(Map.of()));
        assertThat(noTok.isSuccess()).isFalse();
        assertThat(noTok.isRetryable()).isFalse();
        assertThat(noTok.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(govHits.get()).isZero();
        assertThat(providerHits.get()).isZero();
        assertThat(secretLookups.get()).isZero();

        // 2. Orchestrator 503
        govStatus.set(503);
        govResponseJson.set("{\"authorized\":false,\"decision\":\"DENY_GOVERNANCE_ERROR\"}");
        OrchestratorHttpGovernanceClient client =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, SERVICE_TOKEN, props);
        TaskHandlerResult err503 = newHandler(client, true, null).execute(baseContext(Map.of()));
        assertThat(err503.isSuccess()).isFalse();
        assertThat(err503.isRetryable()).isFalse();
        assertThat(err503.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();
        assertThat(secretLookups.get()).isZero();

        // 3. Policy deny / conflict
        govStatus.set(409);
        govResponseJson.set("{\"authorized\":false,\"decision\":\"DENY_APPROVAL_ALREADY_CONSUMED\",\"reason\":\"already used\"}");
        TaskHandlerResult replay = newHandler(client, true, null).execute(baseContext(Map.of("approvalWaitId", 77L)));
        assertThat(replay.isSuccess()).isFalse();
        assertThat(replay.isRetryable()).isFalse();
        assertThat(replay.getErrorMessage()).contains("NOT_DISPATCHED").contains("already used");
        assertThat(providerHits.get()).isZero();
        assertThat(secretLookups.get()).isZero();

        // 4. Null governance client when governance required
        TaskHandlerResult nullClient = newHandler(null, true, null).execute(baseContext(Map.of()));
        assertThat(nullClient.isSuccess()).isFalse();
        assertThat(nullClient.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();

        // 5. Unreachable orchestrator
        OrchestratorHttpGovernanceClient deadClient =
                new OrchestratorHttpGovernanceClient("http://127.0.0.1:1", SERVICE_TOKEN, props);
        TaskHandlerResult dead = newHandler(deadClient, true, null).execute(baseContext(Map.of()));
        assertThat(dead.isSuccess()).isFalse();
        assertThat(dead.isRetryable()).isFalse();
        assertThat(dead.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();
    }

    @Test
    void preservesOutcomeUnknownPostDispatchAndUsesBoundedGovernanceMetricTags() throws Exception {
        govStatus.set(200);
        govResponseJson.set("""
                {
                  "authorized": true,
                  "decision": "AUTHORIZED",
                  "actionHash": "hash-ok",
                  "policyVersion": 3,
                  "consumedWaitId": 77
                }
                """);

        HttpExecutionProperties props = new HttpExecutionProperties();
        OrchestratorHttpGovernanceClient client =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, SERVICE_TOKEN, props);
        HttpCallTaskHandler handler = newHandler(client, true, new SocketTimeoutException("read timed out"));

        TaskHandlerResult res = handler.execute(baseContext(Map.of("approvalWaitId", 77L)));

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.isRetryable()).isFalse();
        assertThat(res.getErrorMessage()).contains("OUTCOME_UNKNOWN");
        assertThat(govHits.get()).isEqualTo(1);
        assertThat(providerHits.get()).isEqualTo(1);

        // Verify no unbounded tags (no workflowId, executionId, host, actionHash, or userId)
        for (Meter m : meterRegistry.getMeters()) {
            if (m.getId().getName().equals("orynx.dag.http.governance")) {
                assertThat(m.getId().getTags()).extracting("key").containsExactly("outcome");
            }
        }
    }

    @Test
    void prodProfileForcesGovernanceAndFailsClosedOnBlankOrLocalhostBaseUrlAndTimeout() throws Exception {
        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setGovernanceEnabled(false); // Attempted opt-out ignored in prod/staging
        props.setGovernanceTimeoutMs(500);

        // 1. Blank orchestrator base URL fails closed
        OrchestratorHttpGovernanceClient blankUrlClient =
                new OrchestratorHttpGovernanceClient("   ", SERVICE_TOKEN, props);
        blankUrlClient.setStrictBaseUrlRequired(true);
        HttpCallTaskHandler prodHandler = newHandler(blankUrlClient, false, null);
        prodHandler.setGovernanceProdProfile(true);
        Map<String, Object> bareCfg = new LinkedHashMap<>();
        bareCfg.put("url", "http://api.trusted.mock/v1/orders");
        bareCfg.put("method", "POST");
        TaskHandlerContext bareCtx = TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(100L).userId(7L).generation(1L)
                .taskKey("call-1").taskType("HTTP_CALL").timeoutMs(5_000L).config(bareCfg).build();

        TaskHandlerResult blankRes = prodHandler.execute(bareCtx);
        assertThat(blankRes.isSuccess()).isFalse();
        assertThat(blankRes.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(govHits.get()).isZero();
        assertThat(providerHits.get()).isZero();
        assertThat(secretLookups.get()).isZero();

        // 2. Localhost orchestrator base URL rejected in strict prod/staging mode
        OrchestratorHttpGovernanceClient localhostClient =
                new OrchestratorHttpGovernanceClient("http://localhost:8082", SERVICE_TOKEN, props);
        localhostClient.setStrictBaseUrlRequired(true);
        prodHandler.setGovernanceClient(localhostClient);
        TaskHandlerResult localhostRes = prodHandler.execute(bareCtx);
        assertThat(localhostRes.isSuccess()).isFalse();
        assertThat(localhostRes.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();

        // 3. Governance RPC timeout fails closed without dispatch
        OrchestratorHttpGovernanceClient timeoutClient =
                new OrchestratorHttpGovernanceClient(orchestratorBaseUrl, SERVICE_TOKEN, props);
        timeoutClient.setHttpExecutor(req -> {
            throw new java.net.http.HttpTimeoutException("governance timed out");
        });
        prodHandler.setGovernanceClient(timeoutClient);
        TaskHandlerResult timeoutRes = prodHandler.execute(bareCtx);
        assertThat(timeoutRes.isSuccess()).isFalse();
        assertThat(timeoutRes.isRetryable()).isFalse();
        assertThat(timeoutRes.getErrorMessage()).contains("NOT_DISPATCHED").contains("GOVERNANCE");
        assertThat(providerHits.get()).isZero();
        assertThat(secretLookups.get()).isZero();
    }
}
