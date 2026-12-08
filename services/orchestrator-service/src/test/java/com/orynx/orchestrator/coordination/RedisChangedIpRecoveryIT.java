package com.orynx.orchestrator.coordination;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Key;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Isolated integration test proving orchestrator-service's Lettuce client recovers
 * automatically when Redis is recreated on an isolated Docker network with a different IP,
 * without restarting orchestrator-service or touching shared infrastructure.
 *
 * <p>Opt-in via Maven profile: {@code ./mvnw verify -Predis-recovery-it -DskipUTs=true}
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisChangedIpRecoveryIT {

    private static final String JWT_SECRET = "orynx-redis-recovery-it-secret-key-at-least-32-bytes!!";
    private static final String REVOKED_KEY_PREFIX = "orynx:auth:revoked:";

    @Test
    void orchestratorReconnectsToReplacementRedisWithDifferentIpWithoutRestart() throws Exception {
        Path jarPath = Paths.get("target", "orchestrator-service-0.0.1-SNAPSHOT.jar").toAbsolutePath();
        assertThat(Files.isRegularFile(jarPath))
                .as("Packaged orchestrator-service JAR must exist at %s (run via `mvnw verify -Predis-recovery-it -DskipUTs=true`)", jarPath)
                .isTrue();

        ImageFromDockerfile orchestratorImage = new ImageFromDockerfile("orynx-orchestrator-redis-recovery-it", true)
                .withFileFromPath("app.jar", jarPath)
                .withDockerfileFromBuilder(builder -> builder
                        .from("eclipse-temurin:21-jre-alpine")
                        .copy("app.jar", "/app/app.jar")
                        .expose(8082)
                        .entryPoint("java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar")
                        .build());

        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        try (Network isolatedNetwork = Network.newNetwork();
             PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17")
                     .withNetwork(isolatedNetwork)
                     .withNetworkAliases("postgres")
                     .withDatabaseName("orynx")
                     .withUsername("orynx")
                     .withPassword("orynx_test_pass")) {

            postgres.start();

            GenericContainer<?> redis1 = new GenericContainer<>("redis:7-alpine")
                    .withNetwork(isolatedNetwork)
                    .withNetworkAliases("redis")
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(30)));

            GenericContainer<?> ipHolder = null;
            GenericContainer<?> redis2 = null;
            GenericContainer<?> orchestrator = null;

            try {
                redis1.start();
                String ip1 = extractNetworkIp(redis1, isolatedNetwork.getId());
                assertThat(ip1).isNotBlank();

                orchestrator = new GenericContainer<>(orchestratorImage)
                        .withNetwork(isolatedNetwork)
                        .withExposedPorts(8082)
                        .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://postgres:5432/orynx")
                        .withEnv("SPRING_DATASOURCE_USERNAME", "orynx")
                        .withEnv("SPRING_DATASOURCE_PASSWORD", "orynx_test_pass")
                        .withEnv("SPRING_DATA_REDIS_HOST", "redis")
                        .withEnv("SPRING_DATA_REDIS_PORT", "6379")
                        .withEnv("SPRING_DATA_REDIS_TIMEOUT", "1000ms")
                        .withEnv("NVIDIA_API_KEY", "test-placeholder-key")
                        .withEnv("JWT_SECRET", JWT_SECRET)
                        .withEnv("ORYNX_JWT_LEGACY_HS256_ENABLED", "true")
                        .withEnv("ORYNX_JWT_REVOCATION_ENABLED", "true")
                        .withEnv("ORYNX_JWT_REVOCATION_FAIL_CLOSED", "true")
                        .withEnv("SPRING_KAFKA_LISTENER_AUTO_STARTUP", "false")
                        .withEnv("ORYNX_OUTBOX_RELAY_ENABLED", "false")
                        .withEnv("ORYNX_OUTBOX_CLEANUP_ENABLED", "false")
                        .withEnv("ORYNX_ADMISSION_RECONCILIATION_INTERVAL", "3600")
                        .waitingFor(Wait.forHttp("/actuator/health/readiness")
                                .forPort(8082)
                                .forStatusCode(200)
                                .withStartupTimeout(Duration.ofSeconds(90)));

                orchestrator.start();

                String baseUrl = "http://" + orchestrator.getHost() + ":" + orchestrator.getMappedPort(8082);
                String orchestratorContainerId = orchestrator.getContainerId();
                String initialStartedAt = inspectContainer(orchestrator).getState().getStartedAt();

                String validJwt = mintHs256Jwt("jti-valid-" + System.nanoTime());
                String revokedInRedis1Jwt = mintHs256Jwt("jti-revoked-r1-" + System.nanoTime());
                String revokedInRedis2Jwt = mintHs256Jwt("jti-revoked-r2-" + System.nanoTime());

                String r1Key = REVOKED_KEY_PREFIX + "jti:" + sha256Hex(extractJti(revokedInRedis1Jwt));
                String r2Key = REVOKED_KEY_PREFIX + "jti:" + sha256Hex(extractJti(revokedInRedis2Jwt));

                // Phase 1: Prove orchestrator exercises redis1 before replacement
                assertThat(redis1.execInContainer("redis-cli", "SET", r1Key, "1").getStdout().trim())
                        .isEqualTo("OK");
                assertThat(getOverviewStatus(http, baseUrl, validJwt)).isEqualTo(200);
                assertThat(getOverviewStatus(http, baseUrl, revokedInRedis2Jwt)).isEqualTo(200);
                assertThat(getOverviewStatus(http, baseUrl, revokedInRedis1Jwt)).isEqualTo(401);

                // Phase 2: Stop redis1, claim ip1 with an unaliased container, and start redis2 on a different IP
                redis1.stop();

                // Verify fail-closed revocation behavior while Redis is down (bounded wait)
                int downStatus = waitForStatus(http, baseUrl, validJwt, 503, Duration.ofSeconds(10));
                assertThat(downStatus).isEqualTo(503);

                ipHolder = new GenericContainer<>("alpine:3.20")
                        .withNetwork(isolatedNetwork)
                        .withCommand("sleep", "120");
                ipHolder.start();

                redis2 = new GenericContainer<>("redis:7-alpine")
                        .withNetwork(isolatedNetwork)
                        .withNetworkAliases("redis")
                        .withExposedPorts(6379)
                        .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(30)));
                redis2.start();

                String ip2 = extractNetworkIp(redis2, isolatedNetwork.getId());
                assertThat(ip2)
                        .as("Replacement Redis container must receive a different IP than %s on isolated network", ip1)
                        .isNotBlank()
                        .isNotEqualTo(ip1);

                // Phase 3: Seed a key only in redis2 and verify orchestrator reconnects without restart
                assertThat(redis2.execInContainer("redis-cli", "SET", r2Key, "1").getStdout().trim())
                        .isEqualTo("OK");

                // Bounded wait for Netty's non-caching DNS resolver (NoopDnsCache) and Lettuce reconnect backoff
                int recoveredStatus = waitForStatus(http, baseUrl, validJwt, 200, Duration.ofSeconds(75));
                assertThat(recoveredStatus)
                        .as("Orchestrator should recover against replacement Redis (%s -> %s) without restart", ip1, ip2)
                        .isEqualTo(200);

                // Prove traffic actually hits redis2 (r2Key is revoked -> 401; r1Key does not exist in redis2 -> 200)
                assertThat(getOverviewStatus(http, baseUrl, revokedInRedis2Jwt)).isEqualTo(401);
                assertThat(getOverviewStatus(http, baseUrl, revokedInRedis1Jwt)).isEqualTo(200);

                // Prove orchestrator container was never restarted
                InspectContainerResponse afterInspect = inspectContainer(orchestrator);
                assertThat(orchestrator.getContainerId()).isEqualTo(orchestratorContainerId);
                assertThat(afterInspect.getState().getStartedAt()).isEqualTo(initialStartedAt);
                assertThat(afterInspect.getRestartCount()).isZero();
            } catch (Throwable t) {
                if (orchestrator != null && orchestrator.isRunning()) {
                    System.err.println("=== orchestrator-service logs (last 80 lines) ===");
                    String logs = orchestrator.getLogs();
                    String[] lines = logs.split("\\R");
                    int start = Math.max(0, lines.length - 80);
                    for (int i = start; i < lines.length; i++) {
                        System.err.println(lines[i]);
                    }
                }
                throw t;
            } finally {
                stopQuietly(orchestrator);
                stopQuietly(redis2);
                stopQuietly(ipHolder);
                stopQuietly(redis1);
            }
        }
    }

    private static String extractNetworkIp(GenericContainer<?> container, String networkId) {
        InspectContainerResponse inspect = inspectContainer(container);
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks == null || networkId == null) {
            return null;
        }
        return networks.values().stream()
                .filter(net -> networkId.equals(net.getNetworkID()))
                .map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank())
                .findFirst()
                .orElse(null);
    }

    private static InspectContainerResponse inspectContainer(GenericContainer<?> container) {
        return container.getDockerClient()
                .inspectContainerCmd(container.getContainerId())
                .exec();
    }

    private static int getOverviewStatus(HttpClient http, String baseUrl, String bearerToken) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/v1/observability/overview"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + bearerToken)
                .GET()
                .build();
        return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static int waitForStatus(
            HttpClient http,
            String baseUrl,
            String bearerToken,
            int expectedStatus,
            Duration timeout
    ) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        int lastStatus = -1;
        while (System.nanoTime() < deadline) {
            lastStatus = getOverviewStatus(http, baseUrl, bearerToken);
            if (lastStatus == expectedStatus) {
                return lastStatus;
            }
            Thread.sleep(1000L);
        }
        return lastStatus;
    }

    private static String mintHs256Jwt(String jti) {
        Key key = Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        Instant now = Instant.now();
        return Jwts.builder()
                .setSubject("redis-recovery-it@orynx.local")
                .setId(jti)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 1L)
                .setIssuedAt(Date.from(now.minusSeconds(5)))
                .setExpiration(Date.from(now.plusSeconds(300)))
                .signWith(key, SignatureAlgorithm.HS256)
                .compact();
    }

    private static String extractJti(String jwt) {
        return Jwts.parserBuilder()
                .setSigningKey(Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8)))
                .build()
                .parseClaimsJws(jwt)
                .getBody()
                .getId();
    }

    private static String sha256Hex(String value) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void stopQuietly(GenericContainer<?> container) {
        if (container != null) {
            try {
                container.stop();
            } catch (Exception ignored) {
            }
        }
    }
}
