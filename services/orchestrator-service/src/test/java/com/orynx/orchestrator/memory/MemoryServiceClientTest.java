package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.common.security.UserContext;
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
}
