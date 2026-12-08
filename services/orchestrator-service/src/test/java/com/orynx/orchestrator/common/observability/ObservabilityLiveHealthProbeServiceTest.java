package com.orynx.orchestrator.common.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.observability.dto.ObservabilityOverviewResponse;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ObservabilityLiveHealthProbeServiceTest {

    private HttpServer authServer;
    private HttpServer planningServer;

    @AfterEach
    void tearDown() {
        UserContext.clear();
        if (authServer != null) {
            authServer.stop(0);
        }
        if (planningServer != null) {
            planningServer.stop(0);
        }
    }

    @Test
    void disabledProbeReturnsEmptyWithoutHttpCalls() throws IOException {
        AtomicInteger requests = new AtomicInteger(0);
        authServer = startHealthServer(200, "{\"status\":\"UP\"}", requests);

        ObservabilityLiveHealthProbeService probeService = new ObservabilityLiveHealthProbeService(
                false,
                500,
                10_000,
                Map.of("auth-service", "http://127.0.0.1:" + authServer.getAddress().getPort()),
                null,
                new SimpleMeterRegistry(),
                new ObjectMapper(),
                Clock.systemUTC()
        );

        assertThat(probeService.isEnabled()).isFalse();
        assertThat(probeService.probeReachableServices()).isEmpty();
        assertThat(requests.get()).isZero();
    }

    @Test
    void probesReachableServicesRecordsMetricsAndRespectsTtlCache() throws IOException {
        AtomicInteger authRequests = new AtomicInteger(0);
        AtomicInteger planningRequests = new AtomicInteger(0);
        authServer = startHealthServer(200, "{\"status\":\"UP\"}", authRequests);
        planningServer = startHealthServer(503, "{\"status\":\"DOWN\"}", planningRequests);

        int unusedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }

        HealthEndpoint healthEndpoint = mock(HealthEndpoint.class);
        when(healthEndpoint.health()).thenReturn(Health.up().build());

        MutableClock clock = new MutableClock(Instant.parse("2026-12-07T15:00:00Z"));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        Map<String, String> urls = new LinkedHashMap<>();
        urls.put("auth-service", "http://127.0.0.1:" + authServer.getAddress().getPort());
        urls.put("planning-service", "http://127.0.0.1:" + planningServer.getAddress().getPort());
        urls.put("memory-service", "http://127.0.0.1:" + unusedPort);

        ObservabilityLiveHealthProbeService probeService = new ObservabilityLiveHealthProbeService(
                true,
                500,
                10_000,
                urls,
                healthEndpoint,
                meterRegistry,
                new ObjectMapper(),
                clock
        );

        Map<String, ObservabilityLiveHealthProbeService.ProbeResult> first = probeService.probeReachableServices();
        assertThat(first).containsKeys("orchestrator-service", "auth-service", "planning-service", "memory-service");
        assertThat(first.get("orchestrator-service"))
                .isEqualTo(new ObservabilityLiveHealthProbeService.ProbeResult("UP", "LIVE_HEALTH_PROBE", true));
        assertThat(first.get("auth-service"))
                .isEqualTo(new ObservabilityLiveHealthProbeService.ProbeResult("UP", "LIVE_HEALTH_PROBE", true));
        assertThat(first.get("planning-service"))
                .isEqualTo(new ObservabilityLiveHealthProbeService.ProbeResult("DOWN", "LIVE_HEALTH_PROBE", true));
        assertThat(first.get("memory-service"))
                .isEqualTo(new ObservabilityLiveHealthProbeService.ProbeResult("DOWN", "LIVE_HEALTH_PROBE", true));

        assertThat(authRequests.get()).isEqualTo(1);
        assertThat(planningRequests.get()).isEqualTo(1);
        assertThat(meterRegistry.get("orynx.observability.health.probes")
                .tag("service", "auth-service").tag("outcome", "UP").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("orynx.observability.health.probes")
                .tag("service", "planning-service").tag("outcome", "DOWN").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("orynx.observability.health.probes")
                .tag("service", "memory-service").tag("outcome", "ERROR").counter().count()).isEqualTo(1.0);

        // Within TTL cache window: no additional HTTP calls
        clock.advanceMillis(5_000);
        probeService.probeReachableServices();
        assertThat(authRequests.get()).isEqualTo(1);

        // After TTL expiry: probes refresh
        clock.advanceMillis(6_000);
        probeService.probeReachableServices();
        assertThat(authRequests.get()).isEqualTo(2);
    }

    @Test
    void observabilityServiceOverlaysLiveResultsAndRequiresAuthBeforeProbing() throws IOException {
        AtomicInteger authRequests = new AtomicInteger(0);
        authServer = startHealthServer(200, "{\"status\":\"UP\"}", authRequests);

        HealthEndpoint healthEndpoint = mock(HealthEndpoint.class);
        when(healthEndpoint.health()).thenReturn(Health.up().build());

        ObservabilityLiveHealthProbeService probeService = new ObservabilityLiveHealthProbeService(
                true,
                500,
                0,
                Map.of("auth-service", "http://127.0.0.1:" + authServer.getAddress().getPort()),
                healthEndpoint,
                new SimpleMeterRegistry(),
                new ObjectMapper(),
                Clock.systemUTC()
        );

        WorkflowRepository workflowRepository = mock(WorkflowRepository.class);
        ExecutionEventRepository executionEventRepository = mock(ExecutionEventRepository.class);
        ObservabilityService observabilityService = new ObservabilityService(
                workflowRepository,
                executionEventRepository,
                new SimpleMeterRegistry(),
                "test",
                false,
                "grpc",
                "parentbased_traceidratio",
                probeService
        );

        // Unauthenticated requests must fail before triggering any probe
        assertThatThrownBy(observabilityService::getOverview).isInstanceOf(UnauthorizedException.class);
        assertThat(authRequests.get()).isZero();

        UserContext.set(99L, "ops@orynx.test");
        when(workflowRepository.countByUserId(99L)).thenReturn(1L);
        when(workflowRepository.countByUserIdAndStatus(99L, WorkflowStatus.RUNNING)).thenReturn(0L);
        when(workflowRepository.countByUserIdAndStatus(99L, WorkflowStatus.COMPLETED)).thenReturn(1L);
        when(workflowRepository.countByUserIdAndStatus(99L, WorkflowStatus.FAILED)).thenReturn(0L);
        when(executionEventRepository.countByWorkflowUserId(99L)).thenReturn(2L);
        when(executionEventRepository.countTracedByWorkflowUserId(99L)).thenReturn(2L);
        when(executionEventRepository.countFailuresByWorkflowUserId(99L)).thenReturn(0L);

        ObservabilityOverviewResponse overview = observabilityService.getOverview();
        assertThat(overview.getServices()).hasSize(7);
        assertThat(authRequests.get()).isEqualTo(1);

        Map<String, ObservabilityOverviewResponse.ServiceObservabilityStatus> byName = new LinkedHashMap<>();
        overview.getServices().forEach(s -> byName.put(s.getName(), s));

        assertThat(byName.get("auth-service").isLiveHealthChecked()).isTrue();
        assertThat(byName.get("auth-service").getStatusSource()).isEqualTo("LIVE_HEALTH_PROBE");
        assertThat(byName.get("auth-service").getTelemetryStatus()).isEqualTo("UP");

        assertThat(byName.get("orchestrator-service").isLiveHealthChecked()).isTrue();
        assertThat(byName.get("orchestrator-service").getStatusSource()).isEqualTo("LIVE_HEALTH_PROBE");
        assertThat(byName.get("orchestrator-service").getTelemetryStatus()).isEqualTo("UP");

        // Unprobed services remain STATIC_INVENTORY
        for (String staticService : new String[]{"gateway-service", "execution-service", "realtime-service"}) {
            assertThat(byName.get(staticService).isLiveHealthChecked()).isFalse();
            assertThat(byName.get(staticService).getStatusSource()).isEqualTo("STATIC_INVENTORY");
            assertThat(byName.get(staticService).getTelemetryStatus()).isEqualTo("INSTRUMENTED");
        }
    }

    @Test
    void concurrentCacheMissesCoalesceIntoSingleFlightProbe() throws Exception {
        AtomicInteger authRequests = new AtomicInteger(0);
        CountDownLatch requestEntered = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);

        authServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authServer.createContext("/actuator/health/readiness", exchange -> {
            authRequests.incrementAndGet();
            requestEntered.countDown();
            try {
                releaseResponse.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        authServer.start();

        ObservabilityLiveHealthProbeService probeService = new ObservabilityLiveHealthProbeService(
                true,
                2000,
                10_000,
                Map.of("auth-service", "http://127.0.0.1:" + authServer.getAddress().getPort()),
                null,
                new SimpleMeterRegistry(),
                new ObjectMapper(),
                Clock.systemUTC()
        );

        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<Map<String, ObservabilityLiveHealthProbeService.ProbeResult>>> futures = new ArrayList<>();
            Callable<Map<String, ObservabilityLiveHealthProbeService.ProbeResult>> task = probeService::probeReachableServices;
            futures.add(callers.submit(task));
            assertThat(requestEntered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 3; i++) {
                futures.add(callers.submit(task));
            }
            Thread.sleep(50);
            releaseResponse.countDown();

            for (Future<Map<String, ObservabilityLiveHealthProbeService.ProbeResult>> future : futures) {
                Map<String, ObservabilityLiveHealthProbeService.ProbeResult> res = future.get(5, TimeUnit.SECONDS);
                assertThat(res.get("auth-service").telemetryStatus()).isEqualTo("UP");
            }
            assertThat(authRequests.get()).isEqualTo(1);
        } finally {
            callers.shutdownNow();
            probeService.shutdown();
        }
    }

    @Test
    void oversizedResponseBodyIsSafelyBoundedAndShutdownTerminatesExecutor() throws IOException {
        AtomicInteger authRequests = new AtomicInteger(0);
        String oversizedBody = "{\"status\":\"UP\",\"padding\":\"" + "x".repeat(16_384) + "\"}";
        authServer = startHealthServer(200, oversizedBody, authRequests);

        ObservabilityLiveHealthProbeService probeService = new ObservabilityLiveHealthProbeService(
                true,
                1000,
                0,
                Map.of("auth-service", "http://127.0.0.1:" + authServer.getAddress().getPort()),
                null,
                new SimpleMeterRegistry(),
                new ObjectMapper(),
                Clock.systemUTC()
        );

        Map<String, ObservabilityLiveHealthProbeService.ProbeResult> results = probeService.probeReachableServices();
        assertThat(authRequests.get()).isEqualTo(1);
        assertThat(results.get("auth-service").telemetryStatus()).isEqualTo("DOWN");
        assertThat(results.get("auth-service").liveHealthChecked()).isTrue();

        assertThat(probeService.isExecutorShutdown()).isFalse();
        probeService.shutdown();
        assertThat(probeService.isExecutorShutdown()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deploymentConfigsProvideAuthServiceUrlWithoutEnablingLiveHealthByDefault() throws IOException {
        Path repoRoot = resolveRepoRoot();
        Yaml yaml = new Yaml();

        Map<String, Object> compose = yaml.load(Files.readString(repoRoot.resolve("docker-compose.yml")));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        Map<String, Object> orchestrator = (Map<String, Object>) services.get("orchestrator-service");
        Map<String, Object> composeEnv = (Map<String, Object>) orchestrator.get("environment");
        assertThat(composeEnv)
                .containsEntry("AUTH_SERVICE_URL", "http://auth-service:8081")
                .containsKey("PLANNING_SERVICE_URL")
                .containsKey("MEMORY_SERVICE_URL")
                .doesNotContainKey("ORYNX_OBSERVABILITY_LIVE_HEALTH_ENABLED");

        Map<String, Object> k8sOrchestratorData = null;
        try (InputStream is = Files.newInputStream(repoRoot.resolve("infra/kubernetes/10-configmaps.yaml"))) {
            for (Object doc : yaml.loadAll(is)) {
                Map<String, Object> map = (Map<String, Object>) doc;
                Map<String, Object> meta = (Map<String, Object>) map.get("metadata");
                if (meta != null && "orchestrator-service-config".equals(meta.get("name"))) {
                    k8sOrchestratorData = (Map<String, Object>) map.get("data");
                    break;
                }
            }
        }
        assertThat(k8sOrchestratorData)
                .isNotNull()
                .containsEntry("AUTH_SERVICE_URL", "http://auth-service.orynx.svc.cluster.local:8081")
                .containsKey("PLANNING_SERVICE_URL")
                .containsKey("MEMORY_SERVICE_URL")
                .doesNotContainKey("ORYNX_OBSERVABILITY_LIVE_HEALTH_ENABLED");

        String appProps = Files.readString(
                repoRoot.resolve("services/orchestrator-service/src/main/resources/application.properties"));
        assertThat(appProps).contains(
                "orynx.observability.live-health.enabled=${ORYNX_OBSERVABILITY_LIVE_HEALTH_ENABLED:false}");
    }

    private static Path resolveRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("docker-compose.yml"))) {
            current = current.getParent();
        }
        assertThat(current).isNotNull();
        return current;
    }

    private static HttpServer startHealthServer(int statusCode, String body, AtomicInteger counter) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health/readiness", exchange -> {
            counter.incrementAndGet();
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceMillis(long millis) {
            this.current = this.current.plusMillis(millis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
