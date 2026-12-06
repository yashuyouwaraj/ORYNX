package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MemoryServiceClientTest {

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void fetchesSnapshotWithServiceAuthForBackgroundAndUserRequests() throws Exception {
        AtomicReference<String> seenServiceAuth = new AtomicReference<>();
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/memory/internal/snapshots", exchange -> {
            seenServiceAuth.set(exchange.getRequestHeaders().getFirst("X-Service-Auth"));
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"memory\":{\"region\":\"us-east-1\"},\"agentMemories\":{\"planner\":{\"tone\":\"concise\"}}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            MemoryServiceClient client = new MemoryServiceClient(true, false, baseUrl, 1500, "svc-secret-token");

            // 1. Background caller (no UserContext token)
            OrganizationalMemoryService.ExecutionMemoryBundle bgBundle =
                    client.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner"));
            assertEquals("svc-secret-token", seenServiceAuth.get());
            assertNull(seenAuth.get());
            assertTrue(seenBody.get().contains("\"executionId\":30"));
            assertEquals("us-east-1", bgBundle.memory().get("region"));
            assertEquals("concise", bgBundle.agentMemories().get("planner").get("tone"));

            // 2. User-initiated caller forwards Bearer token alongside X-Service-Auth
            UserContext.set(10L, "u10@orynx.test", "user-jwt-123");
            client.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner"));
            assertEquals("Bearer user-jwt-123", seenAuth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsClosedOnHttpErrorsMalformedPayloadUnconfiguredTokenAndOutage() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/memory/internal/snapshots", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("X-Service-Auth");
            if ("bad-json".equals(auth)) {
                byte[] resp = "not-json".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } else {
                exchange.sendResponseHeaders(503, -1);
            }
            exchange.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            MemoryServiceClient errClient = new MemoryServiceClient(true, false, baseUrl, 1000, "svc-token");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> errClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));

            MemoryServiceClient malformedClient = new MemoryServiceClient(true, false, baseUrl, 1000, "bad-json");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> malformedClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));

            MemoryServiceClient unconfigured = new MemoryServiceClient(true, false, baseUrl, 1000, "");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> unconfigured.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));
        } finally {
            server.stop(0);
        }

        // Unreachable server fails closed
        MemoryServiceClient deadClient = new MemoryServiceClient(true, false, "http://127.0.0.1:1", 300, "svc-token");
        assertThrows(MemoryServiceUnavailableException.class,
                () -> deadClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));
    }

    @Test
    void handlesTimeoutsFailOpenMismatchedUserContextAndSanitizedAgentKeys() throws Exception {
        AtomicReference<String> seenAuth = new AtomicReference<>();
        AtomicReference<String> seenBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/memory/internal/snapshots", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-Service-Auth");
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            seenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if ("slow-token".equals(token)) {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ignored) {
                }
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            if ("bad-memory-shape".equals(token)) {
                byte[] resp = "{\"memory\":\"not-an-object\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
                return;
            }
            if ("bad-agent-shape".equals(token)) {
                byte[] resp = "{\"memory\":{},\"agentMemories\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
                return;
            }
            if ("forbidden-token".equals(token)) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            byte[] resp = "{\"memory\":{},\"agentMemories\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/v1/memory/internal/entries", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-Service-Auth");
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seenBody.set(body);
            if (!"PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            if ("bad-val-token".equals(token)) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            if ("conflict-token".equals(token)) {
                exchange.sendResponseHeaders(409, -1);
                exchange.close();
                return;
            }
            if (!"ok-token".equals(token)) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            byte[] resp = "{\"id\":10}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            // Timeout fails closed when failOpen=false, and returns empty bundle when failOpen=true
            MemoryServiceClient slowFailClosed = new MemoryServiceClient(true, false, baseUrl, 200, "slow-token");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> slowFailClosed.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner")));

            MemoryServiceClient slowFailOpen = new MemoryServiceClient(true, true, baseUrl, 200, "slow-token");
            OrganizationalMemoryService.ExecutionMemoryBundle openBundle =
                    slowFailOpen.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner"));
            assertNull(openBundle.memory());
            assertNull(openBundle.agentMemories());

            // 403 and malformed 'memory' / 'agentMemories' shapes fail closed
            MemoryServiceClient forbiddenClient = new MemoryServiceClient(true, false, baseUrl, 1000, "forbidden-token");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> forbiddenClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));

            MemoryServiceClient badMemClient = new MemoryServiceClient(true, false, baseUrl, 1000, "bad-memory-shape");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> badMemClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));

            MemoryServiceClient badAgentClient = new MemoryServiceClient(true, false, baseUrl, 1000, "bad-agent-shape");
            assertThrows(MemoryServiceUnavailableException.class,
                    () -> badAgentClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of()));

            // Mismatched UserContext (user 999 != 10) must NOT forward user 999's Bearer token;
            // null/blank/duplicate agentKeys are sanitized cleanly
            UserContext.set(999L, "other@orynx.test", "other-user-jwt");
            MemoryServiceClient okClient = new MemoryServiceClient(true, false, baseUrl, 1000, "ok-token");
            okClient.fetchExecutionMemoryBundle(10L, 20L, null, java.util.Arrays.asList(" planner ", null, "", "planner", "reviewer"));
            assertNull(seenAuth.get());
            assertTrue(seenBody.get().contains("[\"planner\",\"reviewer\"]"));
            assertFalse(seenBody.get().contains("executionId"));

            // Disabled flag & null userId/workflowId guards
            MemoryServiceClient disabled = new MemoryServiceClient(false, false, baseUrl, 1000, "ok-token");
            assertFalse(disabled.isEnabled());
            assertTrue(okClient.isEnabled());
            OrganizationalMemoryService.ExecutionMemoryBundle missingIds =
                    okClient.fetchExecutionMemoryBundle(null, 20L, 30L, List.of());
            assertNull(missingIds.memory());
            assertNull(missingIds.agentMemories());

            // Internal upsert tests (201 success, 400 -> MemoryValidationException, 409 -> MemoryConflictException, 500 -> MemoryServiceUnavailableException)
            UpsertMemoryRequest upsertReq = UpsertMemoryRequest.builder()
                    .scope(MemoryScope.EXECUTION)
                    .scopeKey("30")
                    .memoryKey("summary")
                    .value("done")
                    .sourceAgentKey("planner")
                    .sourceExecutionId(30L)
                    .build();
            okClient.upsertInternal(10L, upsertReq);
            assertTrue(seenBody.get().contains("\"userId\":10"));
            assertTrue(seenBody.get().contains("\"memoryKey\":\"summary\""));

            MemoryServiceClient badValClient = new MemoryServiceClient(true, false, baseUrl, 1000, "bad-val-token");
            assertThrows(MemoryValidationException.class, () -> badValClient.upsertInternal(10L, upsertReq));

            MemoryServiceClient conflictClient = new MemoryServiceClient(true, false, baseUrl, 1000, "conflict-token");
            assertThrows(MemoryConflictException.class, () -> conflictClient.upsertInternal(10L, upsertReq));

            MemoryServiceClient errClient = new MemoryServiceClient(true, false, baseUrl, 1000, "err-token");
            assertThrows(MemoryServiceUnavailableException.class, () -> errClient.upsertInternal(10L, upsertReq));
        } finally {
            server.stop(0);
        }
    }
}
