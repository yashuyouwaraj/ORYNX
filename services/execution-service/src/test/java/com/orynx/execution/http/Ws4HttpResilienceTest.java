package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.observability.ExecutionMetrics;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(value = 15, unit = TimeUnit.SECONDS)
class Ws4HttpResilienceTest {

    private static SsrfProtectionValidator mockHostValidator(HttpExecutionProperties props) {
        return new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUrl(String rawUrl) {
                URI u = URI.create(rawUrl);
                if ("dns-fail.mock".equals(u.getHost())) {
                    throw new SsrfViolationException("DNS resolution failed for host");
                }
                return new ValidatedTarget(u, u.getHost(), u.getPort() > 0 ? u.getPort() : 80,
                        InetAddress.getLoopbackAddress(), "https".equalsIgnoreCase(u.getScheme()));
            }
        };
    }

    private static HttpCallTaskHandler.SocketConnector connectorReturning(SocketSupplier supplier) {
        return new HttpCallTaskHandler.SocketConnector() {
            @Override
            public Socket createPlainSocket() {
                return supplier.get();
            }

            @Override
            public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) {
                throw new UnsupportedOperationException("plain mock only");
            }
        };
    }

    @FunctionalInterface
    interface SocketSupplier {
        Socket get();
    }

    private static Socket mockSocket(
            IOException connectError,
            IOException writeError,
            IOException readError,
            String rawResponse
    ) {
        return new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                if (connectError != null) throw connectError;
            }

            @Override
            public void setSoTimeout(int timeout) {
            }

            @Override
            public OutputStream getOutputStream() {
                return new OutputStream() {
                    private boolean firstByte = true;

                    @Override
                    public void write(int b) throws IOException {
                        if (writeError != null) throw writeError;
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        if (writeError != null && firstByte) {
                            firstByte = false;
                            throw writeError;
                        }
                    }
                };
            }

            @Override
            public InputStream getInputStream() throws IOException {
                if (readError != null) throw readError;
                return new ByteArrayInputStream(rawResponse.getBytes(StandardCharsets.ISO_8859_1));
            }

            @Override
            public synchronized void close() {
            }
        };
    }

    private static TaskHandlerContext ctx(String method, String url, Map<String, Object> extraCfg) {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("method", method);
        cfg.put("url", url);
        if (extraCfg != null) cfg.putAll(extraCfg);
        return TaskHandlerContext.builder()
                .workflowId(10L).runExecutionId(20L).userId(7L).generation(1L)
                .taskKey("ws4-task").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(cfg).build();
    }

    @Test
    void classifiesPreDispatchVsUnknownPostDispatchAndProviderResponses() throws Exception {
        HttpExecutionProperties props = new HttpExecutionProperties();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(meterRegistry);

        // 1. DNS failure -> NOT_DISPATCHED (non-retryable)
        HttpCallTaskHandler dnsHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null, connectorReturning(() -> mockSocket(null, null, null, "")));
        ReflectionTestUtils.setField(dnsHandler, "executionMetrics", metrics);
        TaskHandlerResult dnsRes = dnsHandler.execute(ctx("POST", "http://dns-fail.mock/api", null));
        assertThat(dnsRes.isSuccess()).isFalse();
        assertThat(dnsRes.isRetryable()).isFalse();
        assertThat(dnsRes.getErrorMessage()).contains("outcome=NOT_DISPATCHED");

        // 2. Connect refused before dispatch -> NOT_DISPATCHED (retryable transient)
        HttpCallTaskHandler connectHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(new ConnectException("refused"), null, null, "")));
        ReflectionTestUtils.setField(connectHandler, "executionMetrics", metrics);
        TaskHandlerResult connRes = connectHandler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(connRes.isSuccess()).isFalse();
        assertThat(connRes.isRetryable()).isTrue();
        assertThat(connRes.getErrorMessage()).contains("outcome=NOT_DISPATCHED").contains("category=CONNECT");

        // 3. Partial write failure -> OUTCOME_UNKNOWN; POST NOT auto-retried
        HttpCallTaskHandler partialWriteHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, new IOException("broken pipe"), null, "")));
        ReflectionTestUtils.setField(partialWriteHandler, "executionMetrics", metrics);
        TaskHandlerResult partialRes = partialWriteHandler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(partialRes.isSuccess()).isFalse();
        assertThat(partialRes.isRetryable()).isFalse();
        assertThat(partialRes.getErrorMessage()).contains("outcome=OUTCOME_UNKNOWN");

        // 4. Read timeout after write -> OUTCOME_UNKNOWN; POST & PATCH NOT retried
        HttpCallTaskHandler readTimeoutHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, new SocketTimeoutException("read timed out"), "")));
        ReflectionTestUtils.setField(readTimeoutHandler, "executionMetrics", metrics);
        for (String m : new String[]{"POST", "PATCH"}) {
            TaskHandlerResult r = readTimeoutHandler.execute(ctx(m, "http://api.mock/api", null));
            assertThat(r.isRetryable()).as("%s post-write timeout must not auto-retry", m).isFalse();
            assertThat(r.getErrorMessage()).contains("outcome=OUTCOME_UNKNOWN");
        }
        // GET post-write timeout conservative default: NOT retried unless opted in
        TaskHandlerResult getUnknownDefault = readTimeoutHandler.execute(ctx("GET", "http://get-default.mock/api", null));
        assertThat(getUnknownDefault.isRetryable()).isFalse();
        assertThat(getUnknownDefault.getErrorMessage()).contains("outcome=OUTCOME_UNKNOWN");
        // PUT post-write timeout: NOT retried unless idempotentSafe=true
        assertThat(readTimeoutHandler.execute(ctx("PUT", "http://put-default.mock/api", null)).isRetryable()).isFalse();
        assertThat(readTimeoutHandler.execute(ctx("PUT", "http://put-safe.mock/api", Map.of("idempotentSafe", true))).isRetryable()).isTrue();
        // GET with idempotentSafe=true IS retryable
        assertThat(readTimeoutHandler.execute(ctx("GET", "http://get-safe.mock/api", Map.of("idempotentSafe", true))).isRetryable()).isTrue();

        // 5. Connection reset after write -> OUTCOME_UNKNOWN
        HttpCallTaskHandler resetHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, new IOException("connection reset"), "")));
        TaskHandlerResult resetRes = resetHandler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(resetRes.isRetryable()).isFalse();
        assertThat(resetRes.getErrorMessage()).contains("outcome=OUTCOME_UNKNOWN");

        // 6. Definitive HTTP 400 -> PROVIDER_REJECTED (non-retryable)
        HttpCallTaskHandler r400Handler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, null, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")));
        TaskHandlerResult r400 = r400Handler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(r400.isRetryable()).isFalse();
        assertThat(r400.getErrorMessage()).contains("outcome=PROVIDER_REJECTED").contains("status=400");

        // 7. Definitive HTTP 429 & 503 with Retry-After -> RETRYABLE_PROVIDER_RESPONSE
        HttpCallTaskHandler r429Handler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, null, "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 5\r\nContent-Length: 0\r\n\r\n")));
        TaskHandlerResult r429 = r429Handler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(r429.isRetryable()).isTrue();
        assertThat(r429.getRetryAfterMs()).isEqualTo(5_000L);
        assertThat(r429.getErrorMessage()).contains("outcome=RETRYABLE_PROVIDER_RESPONSE");

        HttpCallTaskHandler r503Handler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, null, "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 120\r\nContent-Length: 0\r\n\r\n")));
        TaskHandlerResult r503 = r503Handler.execute(ctx("POST", "http://api.mock/api", null));
        assertThat(r503.isRetryable()).isTrue();
        assertThat(r503.getRetryAfterMs()).isEqualTo(60_000L);

        // 8. HTTP 502 / 504 -> OUTCOME_UNKNOWN (POST not retried)
        for (int status : new int[]{502, 504}) {
            HttpCallTaskHandler gwHandler = new HttpCallTaskHandler(
                    mockHostValidator(props), props, null,
                    connectorReturning(() -> mockSocket(null, null, null,
                            "HTTP/1.1 " + status + " Gateway Error\r\nContent-Length: 0\r\n\r\n")));
            TaskHandlerResult r = gwHandler.execute(ctx("POST", "http://api.mock/api", null));
            assertThat(r.isRetryable()).isFalse();
            assertThat(r.getErrorMessage()).contains("outcome=OUTCOME_UNKNOWN").contains("status=" + status);
        }

        // 9. HTTP 200 -> PROVIDER_ACCEPTED
        HttpCallTaskHandler okHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, null, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")));
        ReflectionTestUtils.setField(okHandler, "executionMetrics", metrics);
        TaskHandlerResult okRes = okHandler.execute(ctx("GET", "http://api.mock/api", null));
        assertThat(okRes.isSuccess()).isTrue();
        assertThat(okRes.getOutput()).containsEntry("outcome", "PROVIDER_ACCEPTED");

        // 10. Verify bounded, non-sensitive metric names & labels
        Set<String> forbiddenTags = Set.of("url", "host", "hostname", "query", "secret", "requestId", "workflowId", "userId");
        for (Meter m : meterRegistry.getMeters()) {
            for (var tag : m.getId().getTags()) {
                assertThat(forbiddenTags).doesNotContain(tag.getKey());
            }
        }
        assertThat(meterRegistry.find("orynx.dag.http.duration").timers()).isNotEmpty();
        assertThat(meterRegistry.find("orynx.dag.http.outcomes").counters()).isNotEmpty();
        assertThat(meterRegistry.find("orynx.dag.http.errors").counters()).isNotEmpty();
        assertThat(meterRegistry.find("orynx.dag.http.outcome_unknown").counters()).isNotEmpty();
        assertThat(meterRegistry.find("orynx.dag.http.retries").counters()).isNotEmpty();
    }

    @Test
    void enforcesPerHostBulkheadIsolationTimeoutRegistryBoundsAndStressSafety() throws Exception {
        AtomicLong nowMs = new AtomicLong(1_000_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setPerHostMaxConcurrent(2);
        props.setBulkheadAcquireTimeoutMs(80L);
        props.setMaxTrackedHosts(2);
        props.setHostEntryIdleTtlMs(5_000L);

        HttpHostResilienceRegistry registry = new HttpHostResilienceRegistry(props, mutableClock);

        // Two permits for host-a allowed; third times out
        var lease1 = registry.acquire("host-a.example");
        var lease2 = registry.acquire("HOST-A.EXAMPLE.");
        assertThatThrownBy(() -> registry.acquire("host-a.example"))
                .isInstanceOf(HttpHostResilienceRegistry.BulkheadRejectedException.class)
                .hasMessageContaining("timed out");

        // Independent host-b still succeeds immediately
        var leaseB = registry.acquire("host-b.example");
        assertThat(registry.getTrackedHostCount()).isEqualTo(2);

        // Full active registry rejects host-c without unbounded allocation
        assertThatThrownBy(() -> registry.acquire("host-c.example"))
                .isInstanceOf(HttpHostResilienceRegistry.BulkheadRejectedException.class)
                .hasMessageContaining("capacity limit");
        assertThat(registry.getTrackedHostCount()).isEqualTo(2);

        // Release permits; after idle TTL expires, host-c evicts idle entries cleanly
        registry.release(lease1);
        registry.release(lease2);
        registry.release(leaseB);
        nowMs.addAndGet(6_000L);
        var leaseC = registry.acquire("host-c.example");
        registry.release(leaseC);
        assertThat(registry.getTrackedHostCount()).isLessThanOrEqualTo(2);

        // Concurrent stress test: 16 threads, 0 permit leaks
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            AtomicInteger acquired = new AtomicInteger(0);
            for (int i = 0; i < 16; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        var l = registry.acquire("host-c.example");
                        acquired.incrementAndGet();
                        try {
                            Thread.sleep(5);
                        } finally {
                            registry.release(l);
                        }
                        return true;
                    } catch (HttpHostResilienceRegistry.BulkheadRejectedException ex) {
                        return false;
                    }
                }));
            }
            start.countDown();
            for (Future<Boolean> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertThat(acquired.get()).isGreaterThan(0);
            // All permits released: can acquire 2 simultaneously again
            var verify1 = registry.acquire("host-c.example");
            var verify2 = registry.acquire("host-c.example");
            registry.release(verify1);
            registry.release(verify2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void circuitBreakerTripsOnAvailabilityFailuresIsolatesHostsAndRecoversViaHalfOpen() throws Exception {
        AtomicLong nowMs = new AtomicLong(2_000_000L);
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setCircuitBreakerFailureThreshold(5);
        props.setCircuitBreakerOpenDurationMs(30_000L);
        props.setCircuitBreakerHalfOpenProbes(1);

        HttpHostResilienceRegistry registry = new HttpHostResilienceRegistry(props, mutableClock);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(meterRegistry);

        HttpCallTaskHandler failingHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(new ConnectException("down"), null, null, "")),
                registry);
        ReflectionTestUtils.setField(failingHandler, "executionMetrics", metrics);

        // SSRF rejections must NOT trip breaker
        for (int i = 0; i < 6; i++) {
            failingHandler.execute(ctx("GET", "http://dns-fail.mock/api", null));
        }
        assertThat(registry.getState("dns-fail.mock")).isEqualTo(HttpHostResilienceRegistry.BreakerState.CLOSED);

        // 5 consecutive availability failures trip host-bad breaker OPEN
        for (int i = 0; i < 5; i++) {
            failingHandler.execute(ctx("GET", "http://host-bad.mock/api", null));
        }
        assertThat(registry.getState("host-bad.mock")).isEqualTo(HttpHostResilienceRegistry.BreakerState.OPEN);

        // Immediate retry rejected by OPEN breaker as NOT_DISPATCHED / CIRCUIT_OPEN
        TaskHandlerResult openRes = failingHandler.execute(ctx("GET", "http://host-bad.mock/api", null));
        assertThat(openRes.isSuccess()).isFalse();
        assertThat(openRes.getErrorMessage()).contains("outcome=NOT_DISPATCHED").contains("category=CIRCUIT_OPEN");
        assertThat(meterRegistry.find("orynx.dag.http.circuit_breaker.rejected").counters()).isNotEmpty();

        // Unrelated host-good remains CLOSED and succeeds
        HttpCallTaskHandler okHandler = new HttpCallTaskHandler(
                mockHostValidator(props), props, null,
                connectorReturning(() -> mockSocket(null, null, null, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")),
                registry);
        assertThat(okHandler.execute(ctx("GET", "http://host-good.mock/api", null)).isSuccess()).isTrue();

        // Advance past open duration -> HALF_OPEN single probe succeeds -> CLOSED
        nowMs.addAndGet(30_000L);
        var probe = registry.acquire("host-bad.mock");
        assertThat(registry.getState("host-bad.mock")).isEqualTo(HttpHostResilienceRegistry.BreakerState.HALF_OPEN);
        assertThatThrownBy(() -> registry.acquire("host-bad.mock"))
                .isInstanceOf(HttpHostResilienceRegistry.CircuitOpenException.class);
        registry.recordSuccess("host-bad.mock");
        registry.release(probe);
        assertThat(registry.getState("host-bad.mock")).isEqualTo(HttpHostResilienceRegistry.BreakerState.CLOSED);
    }
}
