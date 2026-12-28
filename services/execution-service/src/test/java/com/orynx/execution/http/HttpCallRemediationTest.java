package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.secrets.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * Deterministic regression tests for Step 29 independent audit findings:
 * - S29-M-01: Stable Idempotency-Key across crash recovery / lease reclaim / pause-resume.
 * - S29-M-02: Guaranteed Socket / SSLSocket cleanup on connect, setSoTimeout, and TLS handshake failures.
 * - S29-m-01: Strict HTTP response parsing (chunked overflow/negative/malformed/truncated, Content-Length exact read & truncation).
 * - S29-m-02: Cross-origin redirect stripping of Authorization, Cookie, X-API-Key, AND all secret-bearing custom headers.
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class HttpCallRemediationTest {

    private HttpServer originAServer;
    private HttpServer originBServer;
    private int portA;
    private int portB;
    private ExecutorService rawServerPool;

    private final AtomicReference<Map<String, String>> originBHeaders = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> originAHeaders = new AtomicReference<>();
    private final AtomicReference<String> originABody = new AtomicReference<>();
    private final AtomicReference<String> originAMethod = new AtomicReference<>();
    private final AtomicReference<String> originBBody = new AtomicReference<>();
    private final AtomicReference<String> originBMethod = new AtomicReference<>();
    private final AtomicInteger originBHits = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        rawServerPool = Executors.newCachedThreadPool();
        originBHits.set(0);
        originABody.set(null);
        originAMethod.set(null);
        originBBody.set(null);
        originBMethod.set(null);

        originAServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        portA = originAServer.getAddress().getPort();
        originBServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        portB = originBServer.getAddress().getPort();

        originAServer.createContext("/echo", ex -> {
            Map<String, String> captured = new LinkedHashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> captured.put(k, String.join(",", v)));
            originAHeaders.set(captured);
            originAMethod.set(ex.getRequestMethod());
            originABody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"origin\":\"A\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        originAServer.createContext("/redirect-same-origin", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Location", "http://origin-a.mock.local:" + portA + "/echo");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        originAServer.createContext("/redirect-cross-origin", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Location", "http://origin-b.mock.local:" + portB + "/target");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        for (int statusCode : new int[]{301, 302, 303, 307, 308}) {
            originAServer.createContext("/redirect-cross/" + statusCode, ex -> {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Location", "http://origin-b.mock.local:" + portB + "/target");
                ex.sendResponseHeaders(statusCode, -1);
                ex.close();
            });
            originAServer.createContext("/redirect-same/" + statusCode, ex -> {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().add("Location", "http://origin-a.mock.local:" + portA + "/echo");
                ex.sendResponseHeaders(statusCode, -1);
                ex.close();
            });
        }

        originAServer.createContext("/redirect-to-loopback", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + portB + "/target");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        originBServer.createContext("/target", ex -> {
            originBHits.incrementAndGet();
            Map<String, String> captured = new LinkedHashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> captured.put(k, String.join(",", v)));
            originBHeaders.set(captured);
            originBMethod.set(ex.getRequestMethod());
            originBBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"origin\":\"B\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        originAServer.start();
        originBServer.start();
    }

    @AfterEach
    void tearDown() {
        if (originAServer != null) originAServer.stop(0);
        if (originBServer != null) originBServer.stop(0);
        if (rawServerPool != null) rawServerPool.shutdownNow();
    }

    private HttpCallTaskHandler newHandler(int rawPort, boolean tlsMock, HttpCallTaskHandler.SocketConnector connector) {
        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setMaxResponseBytes(32_768);
        props.setMaxRedirects(3);
        props.setConnectTimeoutMs(3000);
        props.setReadTimeoutMs(3000);

        SsrfProtectionValidator validator = new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUri(URI u) {
                if (u != null) {
                    String host = u.getHost();
                    if ("origin-a.mock.local".equals(host)) {
                        return new ValidatedTarget(u, host, portA, InetAddress.getLoopbackAddress(), false);
                    }
                    if ("origin-b.mock.local".equals(host)) {
                        return new ValidatedTarget(u, host, portB, InetAddress.getLoopbackAddress(), false);
                    }
                    if ("raw.mock.local".equals(host)) {
                        return new ValidatedTarget(u, host, rawPort, InetAddress.getLoopbackAddress(), tlsMock);
                    }
                }
                return super.validateUri(u);
            }
        };

        SecretResolver resolver = (userId, key) -> {
            if (Long.valueOf(7L).equals(userId) && "API_TOKEN".equals(key)) {
                return Optional.of("sk-secret-value-123");
            }
            if (Long.valueOf(7L).equals(userId) && "WEBHOOK_SECRET".equals(key)) {
                return Optional.of("whsec-top-secret-456");
            }
            return Optional.empty();
        };

        return new HttpCallTaskHandler(validator, props, resolver, connector);
    }

    // =========================================================================
    // S29-M-01: Stable Idempotency-Key across recovery & lease reclaim
    // =========================================================================

    @Test
    void s29M01_idempotencyKeyIsStableAcrossLeaseGenerationChangesAndDistinctAcrossRetriesAndTasks() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);

        // Initial run: workflowId=50, runExecutionId=100, generation=1, task=pay
        TaskHandlerResult r1 = handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(100L).userId(7L).generation(1L).taskKey("pay")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "POST", "url", "http://origin-a.mock.local:" + portA + "/echo", "body", "{}"))
                .build());
        assertThat(r1.isSuccess()).isTrue();
        String keyGen1 = originAHeaders.get().get("Idempotency-key");
        assertThat(keyGen1).isEqualTo("orynx-wf-50-exec-100-task-pay");

        // Crash recovery / lease reclaim / resume: SAME runExecutionId=100, DIFFERENT generation=2
        TaskHandlerResult r2 = handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(100L).userId(7L).generation(2L).taskKey("pay")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "POST", "url", "http://origin-a.mock.local:" + portA + "/echo", "body", "{}"))
                .build());
        assertThat(r2.isSuccess()).isTrue();
        String keyGen2 = originAHeaders.get().get("Idempotency-key");
        assertThat(keyGen2).isEqualTo(keyGen1);

        // Explicit new workflow retry: NEW runExecutionId=101 -> distinct key
        TaskHandlerResult r3 = handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(101L).userId(7L).generation(3L).taskKey("pay")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "POST", "url", "http://origin-a.mock.local:" + portA + "/echo", "body", "{}"))
                .build());
        assertThat(r3.isSuccess()).isTrue();
        String keyNewRun = originAHeaders.get().get("Idempotency-key");
        assertThat(keyNewRun).isEqualTo("orynx-wf-50-exec-101-task-pay");
        assertThat(keyNewRun).isNotEqualTo(keyGen1);

        // Different task in same run -> distinct key
        TaskHandlerResult r4 = handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(100L).userId(7L).generation(1L).taskKey("notify")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "POST", "url", "http://origin-a.mock.local:" + portA + "/echo", "body", "{}"))
                .build());
        assertThat(r4.isSuccess()).isTrue();
        assertThat(originAHeaders.get().get("Idempotency-key")).isEqualTo("orynx-wf-50-exec-100-task-notify");

        // Legacy event without runExecutionId -> stable fallback without generation
        TaskHandlerResult r5 = handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).runExecutionId(null).userId(7L).generation(99L).taskKey("legacy")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", "http://origin-a.mock.local:" + portA + "/echo"))
                .build());
        assertThat(r5.isSuccess()).isTrue();
        assertThat(originAHeaders.get().get("Idempotency-key")).isEqualTo("orynx-wf-50-task-legacy");
    }

    // =========================================================================
    // S29-M-02: Socket / SSLSocket cleanup on connect / setSoTimeout / handshake failures
    // =========================================================================

    @Test
    void s29M02_closesRawSocketOnConnectFailureAndPreservesOriginalException() throws Exception {
        AtomicBoolean rawClosed = new AtomicBoolean(false);
        Socket failingConnectSocket = new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) throws IOException {
                throw new IOException("simulated connect refused");
            }

            @Override
            public synchronized void close() {
                rawClosed.set(true);
            }
        };

        HttpCallTaskHandler handler = newHandler(443, false, new HttpCallTaskHandler.SocketConnector() {
            @Override
            public Socket createPlainSocket() {
                return failingConnectSocket;
            }

            @Override
            public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) {
                throw new AssertionError("Should not reach TLS upgrade");
            }
        });

        TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                .workflowId(60L).runExecutionId(200L).userId(7L).generation(1L).taskKey("t1")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", "http://raw.mock.local:443/test"))
                .build());

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.isRetryable()).isTrue();
        assertThat(res.getErrorMessage()).contains("simulated connect refused");
        assertThat(rawClosed.get()).as("rawSocket must be closed on connect failure").isTrue();
    }

    @Test
    void s29M02_closesRawSocketOnSetSoTimeoutFailure() throws Exception {
        AtomicBoolean rawClosed = new AtomicBoolean(false);
        Socket failingTimeoutSocket = new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) {
                // succeed
            }

            @Override
            public synchronized void setSoTimeout(int timeout) throws SocketException {
                throw new SocketException("simulated setSoTimeout failure");
            }

            @Override
            public synchronized void close() {
                rawClosed.set(true);
            }
        };

        HttpCallTaskHandler handler = newHandler(443, false, new HttpCallTaskHandler.SocketConnector() {
            @Override
            public Socket createPlainSocket() {
                return failingTimeoutSocket;
            }

            @Override
            public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) {
                throw new AssertionError("Should not reach TLS upgrade");
            }
        });

        TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                .workflowId(61L).runExecutionId(201L).userId(7L).generation(1L).taskKey("t2")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", "http://raw.mock.local:443/test"))
                .build());

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.getErrorMessage()).contains("simulated setSoTimeout failure");
        assertThat(rawClosed.get()).as("rawSocket must be closed on setSoTimeout failure").isTrue();
    }

    @Test
    void s29M02_closesBothSslAndRawSocketsOnTlsHandshakeFailure() throws Exception {
        AtomicBoolean rawClosed = new AtomicBoolean(false);
        Socket plainSocket = new Socket() {
            @Override
            public void connect(SocketAddress endpoint, int timeout) {
                // succeed
            }

            @Override
            public synchronized void setSoTimeout(int timeout) {
                // succeed
            }

            @Override
            public synchronized void close() {
                rawClosed.set(true);
            }
        };

        SSLSocket mockSslSocket = mock(SSLSocket.class);
        when(mockSslSocket.getSSLParameters()).thenReturn(new SSLParameters());
        doThrow(new SSLHandshakeException("certificate verification failed")).when(mockSslSocket).startHandshake();

        HttpCallTaskHandler handler = newHandler(443, true, new HttpCallTaskHandler.SocketConnector() {
            @Override
            public Socket createPlainSocket() {
                return plainSocket;
            }

            @Override
            public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) {
                return mockSslSocket;
            }
        });

        TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                .workflowId(62L).runExecutionId(202L).userId(7L).generation(1L).taskKey("t3")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", "https://raw.mock.local:443/test"))
                .build());

        assertThat(res.isSuccess()).isFalse();
        assertThat(res.getErrorMessage()).contains("certificate verification failed");
        verify(mockSslSocket, atLeastOnce()).close();
        assertThat(rawClosed.get()).as("rawSocket must be closed on TLS handshake failure").isTrue();
    }

    // =========================================================================
    // S29-m-01: Strict HTTP response parsing (chunked + Content-Length)
    // =========================================================================

    @Test
    void s29m01_rejectsMalformedNegativeOverflowAndTruncatedChunkedResponses() throws Exception {
        // Negative chunk size
        TaskHandlerResult neg = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\nhello\r\n0\r\n\r\n", true);
        assertThat(neg.isSuccess()).isFalse();
        assertThat(neg.getErrorMessage()).contains("chunk size");

        // Malformed hex chunk size
        TaskHandlerResult badHex = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nZZ\r\nhello\r\n0\r\n\r\n", true);
        assertThat(badHex.isSuccess()).isFalse();
        assertThat(badHex.getErrorMessage()).contains("chunk size");

        // Overflow chunk size (exceeds Long / maxBytes)
        TaskHandlerResult overflow = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nffffffffffffffff\r\nhello\r\n", true);
        assertThat(overflow.isSuccess()).isFalse();

        // Truncated chunk (claims 10 bytes, EOF after 3)
        TaskHandlerResult trunc = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\na\r\nabc", true);
        assertThat(trunc.isSuccess()).isFalse();
        assertThat(trunc.getErrorMessage()).contains("Truncated");

        // Valid chunked response exceeding 32 KB cap -> non-retryable ResponseTooLargeException
        String bigChunk = "A".repeat(33_000);
        String bigChunkedResp = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(bigChunk.length()) + "\r\n" + bigChunk + "\r\n0\r\n\r\n";
        TaskHandlerResult tooLarge = executeAgainstRawResponse(bigChunkedResp, true);
        assertThat(tooLarge.isSuccess()).isFalse();
        assertThat(tooLarge.isRetryable()).isFalse();
        assertThat(tooLarge.getErrorMessage()).contains("maximum limit");
    }

    @Test
    void s29m01_readsExactContentLengthWithoutWaitingForServerCloseAndDetectsTruncation() throws Exception {
        // Server sends Content-Length: 5 and keeps socket open (ignores Connection: close)
        // Handler MUST stop after 5 bytes and succeed quickly without hitting read timeout!
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int rawPort = ss.getLocalPort();
            rawServerPool.submit(() -> {
                try (Socket s = ss.accept()) {
                    // Drain request headers briefly
                    byte[] buf = new byte[1024];
                    s.getInputStream().read(buf);
                    OutputStream os = s.getOutputStream();
                    os.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhelloEXTRA_IGNORED".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    releaseServer.await(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            });

            HttpCallTaskHandler handler = newHandler(rawPort, false, null);
            long start = System.currentTimeMillis();
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(70L).runExecutionId(300L).userId(7L).generation(1L).taskKey("cl-exact")
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of("method", "GET", "url", "http://raw.mock.local:" + rawPort + "/exact"))
                    .build());
            long elapsed = System.currentTimeMillis() - start;
            releaseServer.countDown();

            assertThat(res.isSuccess()).isTrue();
            assertThat(res.getOutput().get("body")).isEqualTo("hello");
            assertThat(elapsed).as("Must not wait for server socket close or read timeout").isLessThan(2000L);
        }

        // Truncated Content-Length (declares 20 bytes, sends only 4 and closes)
        TaskHandlerResult truncated = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\nabcd", true);
        assertThat(truncated.isSuccess()).isFalse();
        assertThat(truncated.getErrorMessage()).contains("Truncated");

        // Declared Content-Length > maxBytes (32 KB)
        TaskHandlerResult oversized = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 40000\r\n\r\nshort", true);
        assertThat(oversized.isSuccess()).isFalse();
        assertThat(oversized.isRetryable()).isFalse();
        assertThat(oversized.getErrorMessage()).contains("maximum limit");
    }

    private TaskHandlerResult executeAgainstRawResponse(String rawHttpResponse, boolean closeImmediately) throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int rawPort = ss.getLocalPort();
            rawServerPool.submit(() -> {
                try (Socket s = ss.accept()) {
                    byte[] buf = new byte[1024];
                    s.getInputStream().read(buf);
                    OutputStream os = s.getOutputStream();
                    os.write(rawHttpResponse.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    if (closeImmediately) {
                        s.shutdownOutput();
                    }
                } catch (Exception ignored) {
                }
            });

            HttpCallTaskHandler handler = newHandler(rawPort, false, null);
            return handler.execute(TaskHandlerContext.builder()
                    .workflowId(71L).runExecutionId(301L).userId(7L).generation(1L).taskKey("raw")
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of("method", "GET", "url", "http://raw.mock.local:" + rawPort + "/raw"))
                    .build());
        }
    }

    // =========================================================================
    // S29-m-02: Cross-origin redirect strips ALL sensitive & secret-bearing headers
    // =========================================================================

    @Test
    void s29m02_crossOriginRedirectStripsStandardSensitiveAndCustomSecretBearingHeaders() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);

        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer {{secret:API_TOKEN}}");
        headers.put("Cookie", "session=abc123");
        headers.put("X-API-Key", "static-api-key");
        headers.put("X-Webhook-Secret", "{{secret:WEBHOOK_SECRET}}");
        headers.put("X-Custom-Token", "prefix-{{secret:API_TOKEN}}");
        headers.put("X-Safe-Header", "keep-me");

        TaskHandlerResult cross = handler.execute(TaskHandlerContext.builder()
                .workflowId(80L).runExecutionId(400L).userId(7L).generation(1L).taskKey("redir-cross")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://origin-a.mock.local:" + portA + "/redirect-cross-origin",
                        "headers", headers
                )).build());

        assertThat(cross.isSuccess()).isTrue();
        Map<String, String> receivedOnB = originBHeaders.get();
        assertThat(receivedOnB).isNotNull();

        // Case-insensitive header lookup
        Map<String, String> lowerB = new LinkedHashMap<>();
        receivedOnB.forEach((k, v) -> lowerB.put(k.toLowerCase(), v));

        assertThat(lowerB).doesNotContainKey("authorization");
        assertThat(lowerB).doesNotContainKey("cookie");
        assertThat(lowerB).doesNotContainKey("x-api-key");
        assertThat(lowerB).doesNotContainKey("x-webhook-secret");
        assertThat(lowerB).doesNotContainKey("x-custom-token");
        assertThat(lowerB).containsEntry("x-safe-header", "keep-me");
    }

    @Test
    void s29m02_sameOriginRedirectPreservesHeadersAndLoopbackRedirectRemainsBlocked() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);

        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer {{secret:API_TOKEN}}");
        headers.put("X-Webhook-Secret", "{{secret:WEBHOOK_SECRET}}");

        TaskHandlerResult same = handler.execute(TaskHandlerContext.builder()
                .workflowId(81L).runExecutionId(401L).userId(7L).generation(1L).taskKey("redir-same")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://origin-a.mock.local:" + portA + "/redirect-same-origin",
                        "headers", headers
                )).build());

        assertThat(same.isSuccess()).isTrue();
        Map<String, String> lowerA = new LinkedHashMap<>();
        originAHeaders.get().forEach((k, v) -> lowerA.put(k.toLowerCase(), v));
        assertThat(lowerA).containsEntry("authorization", "Bearer sk-secret-value-123");
        assertThat(lowerA).containsEntry("x-webhook-secret", "whsec-top-secret-456");

        // Redirect to private loopback IP must still be blocked by SSRF
        TaskHandlerResult blocked = handler.execute(TaskHandlerContext.builder()
                .workflowId(82L).runExecutionId(402L).userId(7L).generation(1L).taskKey("redir-ssrf")
                .taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://origin-a.mock.local:" + portA + "/redirect-to-loopback",
                        "headers", headers
                )).build());
        assertThat(blocked.isSuccess()).isFalse();
        assertThat(blocked.isRetryable()).isFalse();
        assertThat(blocked.getErrorMessage()).contains("SSRF");
    }

    // =========================================================================
    // S29-R-m-01: Strict HTTP Response Framing (chunked + Content-Length)
    // =========================================================================

    @Test
    void s29Rm01_rejectsEmptyChunkSizeMalformedExtensionsMissingCrlfInvalidTerminatorAndMalformedTrailers() throws Exception {
        // Empty chunk-size line
        TaskHandlerResult emptyLine = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\n5\r\nhello\r\n0\r\n\r\n", true);
        assertThat(emptyLine.isSuccess()).isFalse();
        assertThat(emptyLine.getErrorMessage()).contains("Empty HTTP chunk-size line");

        // Invalid hex chunk size (+5)
        TaskHandlerResult plusSigned = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n+5\r\nhello\r\n0\r\n\r\n", true);
        assertThat(plusSigned.isSuccess()).isFalse();
        assertThat(plusSigned.getErrorMessage()).contains("chunk size");

        // Malformed chunk extensions
        for (String badExt : new String[]{
                "5;\r\nhello\r\n0\r\n\r\n",
                "5;bad name=1\r\nhello\r\n0\r\n\r\n",
                "5;ext=\r\nhello\r\n0\r\n\r\n",
                "5;ext=\"unterminated\r\nhello\r\n0\r\n\r\n",
                "5;ext=1;\r\nhello\r\n0\r\n\r\n"
        }) {
            TaskHandlerResult res = executeAgainstRawResponse(
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + badExt, true);
            assertThat(res.isSuccess()).as("Malformed extension should fail: %s", badExt).isFalse();
            assertThat(res.getErrorMessage()).contains("extension");
        }

        // Missing CRLF after chunk payload
        TaskHandlerResult missingCrlf = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello0\r\n\r\n", true);
        assertThat(missingCrlf.isSuccess()).isFalse();
        assertThat(missingCrlf.getErrorMessage()).contains("CRLF");

        // Bare LF after chunk payload
        TaskHandlerResult bareLfPayload = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\n0\r\n\r\n", true);
        assertThat(bareLfPayload.isSuccess()).isFalse();
        assertThat(bareLfPayload.getErrorMessage()).contains("CRLF");

        // Invalid chunk terminator (missing final empty CRLF after 0\r\n)
        TaskHandlerResult badTerminator = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n", true);
        assertThat(badTerminator.isSuccess()).isFalse();
        assertThat(badTerminator.getErrorMessage()).contains("terminator");

        // Malformed trailers (missing colon, invalid header name with space)
        TaskHandlerResult trailerNoColon = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nBrokenTrailer\r\n\r\n", true);
        assertThat(trailerNoColon.isSuccess()).isFalse();
        assertThat(trailerNoColon.getErrorMessage()).contains("trailer");

        TaskHandlerResult trailerBadName = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nBad Name: 123\r\n\r\n", true);
        assertThat(trailerBadName.isSuccess()).isFalse();
        assertThat(trailerBadName.getErrorMessage()).contains("trailer");
    }

    @Test
    void s29Rm01_acceptsValidChunkedWithExtensionsAndTrailersAndRejectsDuplicateOrAmbiguousFraming() throws Exception {
        // Valid chunked response with RFC 9112 chunk extensions and trailers
        TaskHandlerResult validChunked = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                        + "5;ext=val;quoted=\"a\\\"b\";flag\r\nhello\r\n"
                        + "6\r\n world\r\n"
                        + "0\r\nX-Checksum: sha256-abc\r\nX-Trace: ok\r\n\r\n",
                true
        );
        assertThat(validChunked.isSuccess()).isTrue();
        assertThat(validChunked.getOutput().get("body")).isEqualTo("hello world");

        // Duplicate identical Content-Length headers -> fail closed
        TaskHandlerResult dupIdentical = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\nhello", true);
        assertThat(dupIdentical.isSuccess()).isFalse();
        assertThat(dupIdentical.getErrorMessage()).contains("Duplicate Content-Length");

        // Conflicting Content-Length headers -> fail closed
        TaskHandlerResult dupConflicting = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 10\r\n\r\nhello", true);
        assertThat(dupConflicting.isSuccess()).isFalse();
        assertThat(dupConflicting.getErrorMessage()).contains("Duplicate Content-Length");

        // Comma-separated Content-Length value -> fail closed
        TaskHandlerResult commaCl = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 5, 5\r\n\r\nhello", true);
        assertThat(commaCl.isSuccess()).isFalse();
        assertThat(commaCl.getErrorMessage()).contains("Invalid Content-Length");

        // Ambiguous Transfer-Encoding + Content-Length -> fail closed
        TaskHandlerResult ambiguous = executeAgainstRawResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n5\r\nhello\r\n0\r\n\r\n", true);
        assertThat(ambiguous.isSuccess()).isFalse();
        assertThat(ambiguous.getErrorMessage()).contains("Ambiguous HTTP framing");
    }

    // =========================================================================
    // S29-R-m-02: Secret-Bearing Request Bodies on Cross-Origin Redirects
    // =========================================================================

    @Test
    void s29Rm02_rejectsCrossOriginRedirectsWhenRequestBodyContainsResolvedSecrets() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);

        // POST, PUT, PATCH with secret-bearing body across 301, 302, 303, 307, 308
        for (String method : new String[]{"POST", "PUT", "PATCH"}) {
            for (int statusCode : new int[]{301, 302, 303, 307, 308}) {
                originBHits.set(0);
                TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                        .workflowId(90L).runExecutionId(500L).userId(7L).generation(1L)
                        .taskKey("sec-body-" + method + "-" + statusCode)
                        .taskType("HTTP_CALL").timeoutMs(5000L)
                        .config(Map.of(
                                "method", method,
                                "url", "http://origin-a.mock.local:" + portA + "/redirect-cross/" + statusCode,
                                "body", "{\"apiKey\":\"{{secret:API_TOKEN}}\"}"
                        )).build());

                assertThat(res.isSuccess())
                        .as("%s with secret body on cross-origin %d must fail closed", method, statusCode)
                        .isFalse();
                assertThat(res.isRetryable()).isFalse();
                assertThat(res.getErrorMessage()).contains("cross-origin redirect refused");
                assertThat(res.getErrorMessage()).doesNotContain("sk-secret-value-123");
                assertThat(originBHits.get())
                        .as("Origin B must NEVER receive a request for %s %d with secret body", method, statusCode)
                        .isZero();
            }
        }
    }

    @Test
    void s29Rm02_preservesNonSecretCrossOriginRedirectsAndSameOriginSecretBodyRedirects() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);

        // Non-secret POST body on cross-origin 307 & 308: allowed under safe redirect policy, sensitive headers stripped
        for (int statusCode : new int[]{307, 308}) {
            originBHits.set(0);
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(91L).runExecutionId(501L).userId(7L).generation(1L)
                    .taskKey("plain-body-" + statusCode)
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "POST",
                            "url", "http://origin-a.mock.local:" + portA + "/redirect-cross/" + statusCode,
                            "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}"),
                            "body", "{\"event\":\"public-ping\"}"
                    )).build());

            assertThat(res.isSuccess()).as("Non-secret POST on cross-origin %d should succeed", statusCode).isTrue();
            assertThat(originBHits.get()).isEqualTo(1);
            assertThat(originBMethod.get()).isEqualTo("POST");
            assertThat(originBBody.get()).isEqualTo("{\"event\":\"public-ping\"}");
            Map<String, String> lowerB = new LinkedHashMap<>();
            originBHeaders.get().forEach((k, v) -> lowerB.put(k.toLowerCase(), v));
            assertThat(lowerB).doesNotContainKey("authorization");
        }

        // Non-secret POST body on cross-origin 301, 302, 303: converted to GET with empty body
        for (int statusCode : new int[]{301, 302, 303}) {
            originBHits.set(0);
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(92L).runExecutionId(502L).userId(7L).generation(1L)
                    .taskKey("plain-post-" + statusCode)
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "POST",
                            "url", "http://origin-a.mock.local:" + portA + "/redirect-cross/" + statusCode,
                            "body", "{\"event\":\"public-ping\"}"
                    )).build());

            assertThat(res.isSuccess()).as("Non-secret POST on cross-origin %d should succeed", statusCode).isTrue();
            assertThat(originBHits.get()).isEqualTo(1);
            assertThat(originBMethod.get()).isEqualTo("GET");
            assertThat(originBBody.get()).isEmpty();
        }

        // Same-origin 307 & 308 with secret-bearing body: allowed and preserves body on same origin
        for (int statusCode : new int[]{307, 308}) {
            originABody.set(null);
            TaskHandlerResult same = handler.execute(TaskHandlerContext.builder()
                    .workflowId(93L).runExecutionId(503L).userId(7L).generation(1L)
                    .taskKey("same-sec-body-" + statusCode)
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "POST",
                            "url", "http://origin-a.mock.local:" + portA + "/redirect-same/" + statusCode,
                            "body", "{\"apiKey\":\"{{secret:API_TOKEN}}\"}"
                    )).build());

            assertThat(same.isSuccess()).as("Same-origin %d with secret body should succeed", statusCode).isTrue();
            assertThat(originAMethod.get()).isEqualTo("POST");
            assertThat(originABody.get()).isEqualTo("{\"apiKey\":\"sk-secret-value-123\"}");
        }
    }

    @Test
    void ws1_postToGetRedirectRemovesStaleContentTypeAndMetadataHeaders() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);
        for (int statusCode : new int[]{301, 302, 303}) {
            originBHeaders.set(null);
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(94L).runExecutionId(601L).userId(7L).generation(1L)
                    .taskKey("redir-ct-" + statusCode)
                    .taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "POST",
                            "url", "http://origin-a.mock.local:" + portA + "/redirect-cross/" + statusCode,
                            "headers", Map.of(
                                    "Content-Type", "application/json",
                                    "Content-Encoding", "gzip",
                                    "Content-Language", "en-US",
                                    "X-Trace-Note", "keep-me"
                            ),
                            "body", "{\"event\":\"public\"}"
                    )).build());

            assertThat(res.isSuccess()).as("Redirect %d should succeed", statusCode).isTrue();
            assertThat(originBMethod.get()).isEqualTo("GET");
            Map<String, String> seen = new LinkedHashMap<>();
            originBHeaders.get().forEach((k, v) -> seen.put(k.toLowerCase(java.util.Locale.ROOT), v));
            assertThat(seen).doesNotContainKeys("content-type", "content-encoding", "content-language", "content-location");
            assertThat(seen.get("x-trace-note")).isEqualTo("keep-me");
        }
    }

    @Test
    void ws1_formatsIpv6HostHeaderWithBracketsAndStripsCallerHost() throws Exception {
        AtomicReference<String> seenHost = new AtomicReference<>();
        try (ServerSocket serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int rawPort = serverSocket.getLocalPort();
            rawServerPool.submit(() -> {
                try (Socket client = serverSocket.accept()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(java.util.Locale.ROOT).startsWith("host:")) {
                            seenHost.set(line.substring(5).trim());
                        }
                    }
                    String resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
                    client.getOutputStream().write(resp.getBytes(StandardCharsets.ISO_8859_1));
                    client.getOutputStream().flush();
                } catch (IOException ignored) {
                }
            });

            HttpExecutionProperties props = new HttpExecutionProperties();
            SsrfProtectionValidator v6Validator = new SsrfProtectionValidator(props) {
                @Override
                public ValidatedTarget validateUrl(String rawUrl) {
                    URI u = URI.create(rawUrl);
                    return new ValidatedTarget(u, "2606:2800:220:1:248:1893:25c8:1946", rawPort, InetAddress.getLoopbackAddress(), false);
                }
            };
            HttpCallTaskHandler handler = new HttpCallTaskHandler(v6Validator, props, null);
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(95L).runExecutionId(602L).userId(7L).generation(1L)
                    .taskKey("ipv6-host").taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "GET",
                            "url", "http://[2606:2800:220:1:248:1893:25c8:1946]:" + rawPort + "/",
                            "headers", Map.of("Host", "evil.spoofed.example")
                    )).build());

            assertThat(res.isSuccess()).isTrue();
            assertThat(seenHost.get()).isEqualTo("[2606:2800:220:1:248:1893:25c8:1946]:" + rawPort);
        }
    }

    @Test
    void ws1_rejectsInvalidHeaderTokensAndControlChars() throws Exception {
        HttpCallTaskHandler handler = newHandler(0, false, null);
        String[] badNames = {"X-Bad Header", "X-Bad\r\n", "X-Bad\0", "X-Bad:foo", "X-Bad\tName", " X-Leading"};
        for (String name : badNames) {
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(96L).runExecutionId(603L).userId(7L).generation(1L)
                    .taskKey("bad-hdr").taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "GET",
                            "url", "http://origin-a.mock.local:" + portA + "/echo",
                            "headers", Map.of(name, "value")
                    )).build());
            assertThat(res.isSuccess()).as("Header name '%s' must be rejected", name).isFalse();
            assertThat(res.isRetryable()).isFalse();
        }

        String[] badValues = {"val\0ue", "val\rue", "val\nue", "val\u007fue"};
        for (String val : badValues) {
            TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                    .workflowId(96L).runExecutionId(604L).userId(7L).generation(1L)
                    .taskKey("bad-val").taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", "GET",
                            "url", "http://origin-a.mock.local:" + portA + "/echo",
                            "headers", Map.of("X-Ok", val)
                    )).build());
            assertThat(res.isSuccess()).as("Control char header value must be rejected").isFalse();
            assertThat(res.isRetryable()).isFalse();
        }
    }

    @Test
    void ws1_redactsUrlBase64AndJsonEscapedSecretEchoesWithoutCorruptingOutput() throws Exception {
        String complexSecret = "sk/test+\"a=b\"&c 1";
        String urlPlus = java.net.URLEncoder.encode(complexSecret, StandardCharsets.UTF_8);
        StringBuilder lowerBuilder = new StringBuilder();
        char[] chars = urlPlus.replace("+", "%20").toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] == '%' && i + 2 < chars.length) {
                lowerBuilder.append('%')
                        .append(Character.toLowerCase(chars[i + 1]))
                        .append(Character.toLowerCase(chars[i + 2]));
                i += 2;
            } else {
                lowerBuilder.append(chars[i]);
            }
        }
        String urlPct20Lower = lowerBuilder.toString();
        String b64 = java.util.Base64.getEncoder().encodeToString(complexSecret.getBytes(StandardCharsets.UTF_8));
        String b64NoPad = java.util.Base64.getEncoder().withoutPadding().encodeToString(complexSecret.getBytes(StandardCharsets.UTF_8));
        String jsonEsc = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(complexSecret);
        jsonEsc = jsonEsc.substring(1, jsonEsc.length() - 1);
        String jsonSlashEsc = jsonEsc.replace("/", "\\/");

        String responsePayload = String.format(
                "{\"ok\":true,\"lit\":\"%s\",\"u1\":\"%s\",\"u2\":\"%s\",\"b1\":\"%s\",\"b2\":\"%s\",\"j1\":\"%s\",\"j2\":\"%s\"}",
                "keep-safe-data",
                urlPlus,
                urlPct20Lower,
                b64,
                b64NoPad,
                jsonEsc,
                jsonSlashEsc
        );

        originAServer.createContext("/echo-encoded", ex -> {
            byte[] resp = responsePayload.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });

        HttpExecutionProperties props = new HttpExecutionProperties();
        SsrfProtectionValidator validator = new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUri(URI u) {
                return new ValidatedTarget(u, "origin-a.mock.local", portA, InetAddress.getLoopbackAddress(), false);
            }
        };
        HttpCallTaskHandler handler = new HttpCallTaskHandler(
                validator,
                props,
                (uid, key) -> Optional.of(complexSecret)
        );

        TaskHandlerResult res = handler.execute(TaskHandlerContext.builder()
                .workflowId(97L).runExecutionId(605L).userId(7L).generation(1L)
                .taskKey("redact-enc").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://origin-a.mock.local:" + portA + "/echo-encoded",
                        "headers", Map.of("X-Secret", "{{secret:COMPLEX}}")
                )).build());

        assertThat(res.isSuccess()).isTrue();
        String body = String.valueOf(res.getOutput().get("body"));
        assertThat(body).contains("keep-safe-data");
        assertThat(body).contains("[REDACTED]");
        assertThat(body).doesNotContain(complexSecret);
        assertThat(body).doesNotContain(urlPlus);
        assertThat(body).doesNotContain(urlPct20Lower);
        assertThat(body).doesNotContain(b64);
        assertThat(body).doesNotContain(b64NoPad);
        assertThat(body).doesNotContain(jsonEsc);
        assertThat(body).doesNotContain(jsonSlashEsc);
    }
}
