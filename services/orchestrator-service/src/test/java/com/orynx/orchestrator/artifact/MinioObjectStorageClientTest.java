package com.orynx.orchestrator.artifact;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Workstream F: Live HTTP round-trip verification of MinioObjectStorageClient
 * against an in-process S3-compatible HTTP test server (zero extra Docker RAM).
 */
class MinioObjectStorageClientTest {

    @Test
    void minioClientRoundTripsPutGetHeadDeleteWithSigV4AndHandles404() throws IOException {
        Map<String, byte[]> bucket = new ConcurrentHashMap<>();
        AtomicReference<String> lastAuthHeader = new AtomicReference<>();
        AtomicReference<String> lastShaHeader = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/orynx-artifacts/", exchange -> {
            String key = exchange.getRequestURI().getPath();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String sha = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
            lastAuthHeader.set(auth);
            lastShaHeader.set(sha);

            if (auth == null || !auth.startsWith("AWS4-HMAC-SHA256 ")) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            switch (exchange.getRequestMethod()) {
                case "PUT" -> {
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    bucket.put(key, body);
                    exchange.sendResponseHeaders(200, -1);
                }
                case "GET" -> {
                    byte[] data = bucket.get(key);
                    if (data == null) {
                        exchange.sendResponseHeaders(404, -1);
                    } else {
                        exchange.sendResponseHeaders(200, data.length);
                        exchange.getResponseBody().write(data);
                    }
                }
                case "HEAD" -> exchange.sendResponseHeaders(bucket.containsKey(key) ? 200 : 404, -1);
                case "DELETE" -> {
                    bucket.remove(key);
                    exchange.sendResponseHeaders(204, -1);
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
            exchange.close();
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            ArtifactProperties props = new ArtifactProperties();
            props.setBackend("minio");
            props.setMinioEndpoint("http://127.0.0.1:" + port);
            props.setMinioBucket("orynx-artifacts");
            props.setMinioAccessKey("ak-test");
            props.setMinioSecretKey("sk-test");
            props.setMinioRegion("us-east-1");

            MinioObjectStorageClient client = new MinioObjectStorageClient(props);
            assertEquals("MINIO", client.backendName());

            assertThrows(SecurityException.class, () -> client.put("../escape.bin", new byte[]{1}, "application/octet-stream"));

            byte[] payload = "{\"artifact\":\"verified\"}".getBytes(StandardCharsets.UTF_8);
            client.put("org-10/art-abc.bin", payload, "application/json");
            assertTrue(lastAuthHeader.get().contains("Credential=ak-test/"));
            assertEquals(MinioObjectStorageClient.sha256Hex(payload), lastShaHeader.get());

            assertTrue(client.exists("org-10/art-abc.bin"));
            assertArrayEquals(payload, client.get("org-10/art-abc.bin"));

            client.delete("org-10/art-abc.bin");
            assertFalse(client.exists("org-10/art-abc.bin"));
            assertThrows(IllegalArgumentException.class, () -> client.get("org-10/art-abc.bin"));
        } finally {
            server.stop(0);
        }
    }
}
