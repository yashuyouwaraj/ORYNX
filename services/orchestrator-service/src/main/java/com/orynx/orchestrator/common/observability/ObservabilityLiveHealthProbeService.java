package com.orynx.orchestrator.common.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.Status;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in, bounded, non-blocking live readiness probe aggregator for services
 * reachable from orchestrator-service within existing Kubernetes NetworkPolicy egress.
 *
 * <p>Gateway, execution, and realtime services are intentionally excluded from probing
 * so orchestrator-service never requires expanded network egress; those services remain
 * {@code STATIC_INVENTORY} in {@link ObservabilityService}.</p>
 */
@Service
public class ObservabilityLiveHealthProbeService {

    public record ProbeResult(String telemetryStatus, String statusSource, boolean liveHealthChecked) {
    }

    private record CachedSnapshot(Instant expiresAt, Map<String, ProbeResult> results) {
    }

    static final String SOURCE_LIVE_HEALTH_PROBE = "LIVE_HEALTH_PROBE";
    private static final String READINESS_PATH = "/actuator/health/readiness";
    private static final int PROBE_POOL_THREADS = 3;
    static final int MAX_RESPONSE_BODY_BYTES = 4096;

    private final boolean enabled;
    private final int timeoutMs;
    private final long cacheTtlMs;
    private final Map<String, String> remoteServiceBaseUrls;
    private final HealthEndpoint localHealthEndpoint;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final HttpClient httpClient;
    private final ExecutorService probeExecutor;
    private final AtomicReference<CompletableFuture<Map<String, ProbeResult>>> inFlightProbe = new AtomicReference<>();

    private volatile CachedSnapshot cachedSnapshot;

    @Autowired
    public ObservabilityLiveHealthProbeService(
            @Value("${orynx.observability.live-health.enabled:false}") boolean enabled,
            @Value("${orynx.observability.live-health.timeout-ms:1000}") int timeoutMs,
            @Value("${orynx.observability.live-health.cache-ttl-ms:10000}") long cacheTtlMs,
            @Value("${AUTH_SERVICE_URL:http://localhost:8081}") String authServiceUrl,
            @Value("${planning.service.url:http://localhost:8083}") String planningServiceUrl,
            @Value("${orynx.memory.service.base-url:http://localhost:8086}") String memoryServiceUrl,
            @Autowired(required = false) HealthEndpoint localHealthEndpoint,
            @Autowired(required = false) MeterRegistry meterRegistry,
            ObjectMapper objectMapper
    ) {
        this(
                enabled,
                timeoutMs,
                cacheTtlMs,
                buildRemoteUrls(authServiceUrl, planningServiceUrl, memoryServiceUrl),
                localHealthEndpoint,
                meterRegistry,
                objectMapper,
                Clock.systemUTC()
        );
    }

    ObservabilityLiveHealthProbeService(
            boolean enabled,
            int timeoutMs,
            long cacheTtlMs,
            Map<String, String> remoteServiceBaseUrls,
            HealthEndpoint localHealthEndpoint,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.enabled = enabled;
        this.timeoutMs = Math.max(100, Math.min(timeoutMs, 5000));
        this.cacheTtlMs = Math.max(0L, Math.min(cacheTtlMs, 60_000L));
        this.remoteServiceBaseUrls = remoteServiceBaseUrls == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(remoteServiceBaseUrls));
        this.localHealthEndpoint = localHealthEndpoint;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(this.timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        AtomicInteger threadCounter = new AtomicInteger(1);
        this.probeExecutor = Executors.newFixedThreadPool(PROBE_POOL_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "orynx-obs-health-probe-" + threadCounter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        probeExecutor.shutdownNow();
    }

    boolean isExecutorShutdown() {
        return probeExecutor.isShutdown();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Map<String, ProbeResult> probeReachableServices() {
        if (!enabled) {
            return Map.of();
        }
        Instant now = clock.instant();
        CachedSnapshot snapshot = cachedSnapshot;
        if (cacheTtlMs > 0 && snapshot != null && now.isBefore(snapshot.expiresAt())) {
            return snapshot.results();
        }

        CompletableFuture<Map<String, ProbeResult>> existing = inFlightProbe.get();
        if (existing != null) {
            return existing.join();
        }

        CompletableFuture<Map<String, ProbeResult>> newFuture = new CompletableFuture<>();
        if (!inFlightProbe.compareAndSet(null, newFuture)) {
            CompletableFuture<Map<String, ProbeResult>> winner = inFlightProbe.get();
            return winner != null ? winner.join() : executeProbeFanOut(clock.instant());
        }

        try {
            Map<String, ProbeResult> results = executeProbeFanOut(now);
            newFuture.complete(results);
            return results;
        } catch (Throwable ex) {
            newFuture.completeExceptionally(ex);
            throw ex;
        } finally {
            inFlightProbe.compareAndSet(newFuture, null);
        }
    }

    private Map<String, ProbeResult> executeProbeFanOut(Instant now) {
        Map<String, CompletableFuture<ProbeResult>> futures = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : remoteServiceBaseUrls.entrySet()) {
            String serviceName = entry.getKey();
            String baseUrl = entry.getValue();
            futures.put(serviceName, CompletableFuture.supplyAsync(() -> probeRemote(serviceName, baseUrl), probeExecutor));
        }

        Map<String, ProbeResult> results = new LinkedHashMap<>();
        results.put("orchestrator-service", probeLocalOrchestrator());
        for (Map.Entry<String, CompletableFuture<ProbeResult>> entry : futures.entrySet()) {
            String serviceName = entry.getKey();
            try {
                results.put(serviceName, entry.getValue().join());
            } catch (Exception ex) {
                recordProbeMetric(serviceName, "ERROR");
                results.put(serviceName, new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true));
            }
        }

        Map<String, ProbeResult> immutableResults = Collections.unmodifiableMap(results);
        if (cacheTtlMs > 0) {
            cachedSnapshot = new CachedSnapshot(now.plusMillis(cacheTtlMs), immutableResults);
        }
        return immutableResults;
    }

    private ProbeResult probeLocalOrchestrator() {
        boolean isUp = true;
        if (localHealthEndpoint != null) {
            try {
                Status status = localHealthEndpoint.health().getStatus();
                isUp = Status.UP.equals(status);
            } catch (Exception ex) {
                recordProbeMetric("orchestrator-service", "ERROR");
                return new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true);
            }
        }
        String outcome = isUp ? "UP" : "DOWN";
        recordProbeMetric("orchestrator-service", outcome);
        return new ProbeResult(outcome, SOURCE_LIVE_HEALTH_PROBE, true);
    }

    private ProbeResult probeRemote(String serviceName, String baseUrl) {
        URI readinessUri = resolveReadinessUri(baseUrl);
        if (readinessUri == null) {
            recordProbeMetric(serviceName, "ERROR");
            return new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true);
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(readinessUri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            String body;
            try (InputStream is = response.body()) {
                byte[] bounded = is != null ? is.readNBytes(MAX_RESPONSE_BODY_BYTES) : new byte[0];
                body = new String(bounded, StandardCharsets.UTF_8);
            }
            if (response.statusCode() == 200 && isStatusUp(body)) {
                recordProbeMetric(serviceName, "UP");
                return new ProbeResult("UP", SOURCE_LIVE_HEALTH_PROBE, true);
            }
            recordProbeMetric(serviceName, "DOWN");
            return new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            recordProbeMetric(serviceName, "ERROR");
            return new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true);
        } catch (Exception ex) {
            recordProbeMetric(serviceName, "ERROR");
            return new ProbeResult("DOWN", SOURCE_LIVE_HEALTH_PROBE, true);
        }
    }

    private boolean isStatusUp(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return false;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            return "UP".equalsIgnoreCase(root.path("status").asText(""));
        } catch (Exception ex) {
            return false;
        }
    }

    private URI resolveReadinessUri(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return null;
        }
        try {
            String trimmed = baseUrl.trim().replaceAll("/+$", "");
            URI uri = URI.create(trimmed + READINESS_PATH);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return null;
            }
            if (uri.getHost() == null || uri.getRawUserInfo() != null) {
                return null;
            }
            return uri;
        } catch (Exception ex) {
            return null;
        }
    }

    private void recordProbeMetric(String serviceName, String outcome) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("orynx.observability.health.probes")
                .tag("service", serviceName)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .increment();
    }

    private static Map<String, String> buildRemoteUrls(
            String authServiceUrl,
            String planningServiceUrl,
            String memoryServiceUrl
    ) {
        Map<String, String> urls = new LinkedHashMap<>();
        urls.put("auth-service", authServiceUrl);
        urls.put("planning-service", planningServiceUrl);
        urls.put("memory-service", memoryServiceUrl);
        return urls;
    }
}
