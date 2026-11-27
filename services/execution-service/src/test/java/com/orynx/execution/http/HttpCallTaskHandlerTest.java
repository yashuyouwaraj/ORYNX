package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.secrets.SecretResolver;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class HttpCallTaskHandlerTest {

    private HttpServer server;
    private int port;
    private HttpCallTaskHandler handler;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = server.getAddress().getPort();

        server.createContext("/echo", exchange -> {
            lastMethod.set(exchange.getRequestMethod());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            lastBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            byte[] resp = ("{\"method\":\"" + exchange.getRequestMethod() + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });

        server.createContext("/status/429", ex -> {
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/status/503", ex -> {
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        server.createContext("/status/400", ex -> {
            ex.sendResponseHeaders(400, -1);
            ex.close();
        });
        server.createContext("/status/404", ex -> {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/huge", ex -> {
            byte[] big = "A".repeat(40_000).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, big.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(big);
            }
        });
        server.createContext("/redirect-to-loopback", ex -> {
            ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/echo");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/echo-secret-back", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            byte[] resp = ("leaked=" + auth).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        // Allow test.mock.local to pin to local HttpServer loopback while keeping real SSRF blocking for 127.0.0.1
        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setMaxResponseBytes(32_768);
        props.setMaxRedirects(3);

        SsrfProtectionValidator testAwareValidator = new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUrl(String rawUrl) {
                if (rawUrl != null && rawUrl.contains("test.mock.local")) {
                    java.net.URI u = java.net.URI.create(rawUrl);
                    return new ValidatedTarget(u, "test.mock.local", port, InetAddress.getLoopbackAddress(), false);
                }
                return super.validateUrl(rawUrl);
            }
        };

        SecretResolver resolver = (userId, key) -> {
            if (Long.valueOf(7L).equals(userId) && "API_TOKEN".equals(key)) {
                return Optional.of("sk-live-secret-999");
            }
            return Optional.empty();
        };

        handler = new HttpCallTaskHandler(testAwareValidator, props, resolver);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void executesAllFiveHttpMethodsWithSecretInjectionAndDeterministicIdempotencyKey() throws Exception {
        for (String method : new String[]{"GET", "POST", "PUT", "PATCH", "DELETE"}) {
            TaskHandlerContext ctx = TaskHandlerContext.builder()
                    .workflowId(50L).runExecutionId(100L).userId(7L).generation(2L).taskKey("call1").taskType("HTTP_CALL").timeoutMs(5000L)
                    .config(Map.of(
                            "method", method,
                            "url", "http://test.mock.local:" + port + "/echo",
                            "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}"),
                            "body", method.equals("GET") || method.equals("DELETE") ? "" : "{\"ok\":true}"
                    )).build();

            TaskHandlerResult res = handler.execute(ctx);
            assertThat(res.isSuccess()).as("Method %s should succeed", method).isTrue();
            assertThat(lastMethod.get()).isEqualTo(method);
            assertThat(lastAuth.get()).isEqualTo("Bearer sk-live-secret-999");
            assertThat(lastIdempotencyKey.get()).isEqualTo("orynx-wf-50-exec-100-task-call1");
            assertThat(res.getOutput()).containsEntry("statusCode", 200);
            assertThat(String.valueOf(res.getOutput())).doesNotContain("sk-live-secret-999");
        }
    }

    @Test
    void classifiesRetryableVsNonRetryableStatusCodesAndSsrfViolations() throws Exception {
        // Retryable: 429, 503
        assertThat(callUrl("http://test.mock.local:" + port + "/status/429").isRetryable()).isTrue();
        assertThat(callUrl("http://test.mock.local:" + port + "/status/503").isRetryable()).isTrue();

        // Non-retryable: 400, 404, SSRF, redirect-to-loopback, oversized body
        TaskHandlerResult r400 = callUrl("http://test.mock.local:" + port + "/status/400");
        assertThat(r400.isSuccess()).isFalse();
        assertThat(r400.isRetryable()).isFalse();

        TaskHandlerResult r404 = callUrl("http://test.mock.local:" + port + "/status/404");
        assertThat(r404.isSuccess()).isFalse();
        assertThat(r404.isRetryable()).isFalse();

        TaskHandlerResult ssrf = callUrl("http://169.254.169.254/latest/meta-data/");
        assertThat(ssrf.isSuccess()).isFalse();
        assertThat(ssrf.isRetryable()).isFalse();
        assertThat(ssrf.getErrorMessage()).contains("SSRF");

        TaskHandlerResult redir = callUrl("http://test.mock.local:" + port + "/redirect-to-loopback");
        assertThat(redir.isSuccess()).isFalse();
        assertThat(redir.isRetryable()).isFalse();
        assertThat(redir.getErrorMessage()).contains("SSRF");

        TaskHandlerResult huge = callUrl("http://test.mock.local:" + port + "/huge");
        assertThat(huge.isSuccess()).isFalse();
        assertThat(huge.isRetryable()).isFalse();
        assertThat(huge.getErrorMessage()).contains("maximum limit");
    }

    @Test
    void redactsResolvedSecretsIfEchoedInResponseAndFailsNonRetryableForUnownedSecret() throws Exception {
        TaskHandlerContext echoCtx = TaskHandlerContext.builder()
                .workflowId(51L).userId(7L).generation(1L).taskKey("t1").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://test.mock.local:" + port + "/echo-secret-back",
                        "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}")
                )).build();
        TaskHandlerResult echoed = handler.execute(echoCtx);
        assertThat(echoed.isSuccess()).isTrue();
        assertThat(String.valueOf(echoed.getOutput().get("body"))).doesNotContain("sk-live-secret-999").contains("[REDACTED]");

        // User 99 does not own API_TOKEN -> non-retryable failure
        TaskHandlerContext unownedCtx = TaskHandlerContext.builder()
                .workflowId(52L).userId(99L).generation(1L).taskKey("t2").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of(
                        "method", "GET",
                        "url", "http://test.mock.local:" + port + "/echo",
                        "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}")
                )).build();
        TaskHandlerResult unowned = handler.execute(unownedCtx);
        assertThat(unowned.isSuccess()).isFalse();
        assertThat(unowned.isRetryable()).isFalse();
        assertThat(unowned.getErrorMessage()).contains("not found");
    }

    private TaskHandlerResult callUrl(String url) throws Exception {
        return handler.execute(TaskHandlerContext.builder()
                .workflowId(50L).userId(7L).generation(1L).taskKey("k").taskType("HTTP_CALL").timeoutMs(5000L)
                .config(Map.of("method", "GET", "url", url)).build());
    }
}
