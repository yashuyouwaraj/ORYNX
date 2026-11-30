package com.orynx.gateway;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointProperties;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointProperties;
import org.springframework.boot.actuate.endpoint.Show;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "orynx.jwt.revocation.enabled=false",
                "management.health.redis.enabled=false",
                "management.endpoints.web.exposure.include=*,health,env,beans,mappings",
                "management.endpoints.web.exposure.exclude=",
                "management.endpoints.web.discovery.enabled=true",
                "management.endpoint.health.show-details=always",
                "management.endpoint.health.show-components=always",
                "management.endpoint.health.group.readiness.show-details=always",
                "management.endpoint.health.group.readiness.show-components=always",
                "management.endpoint.gateway.access=unrestricted"
        }
)
@AutoConfigureWebTestClient
class GatewayActuatorOverrideSecurityTest {

    private static final KeyPair TEST_KEY_PAIR = generateRsa();

    private static KeyPair generateRsa() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void jwtProps(DynamicPropertyRegistry registry) {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(TEST_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> pubPem);
        registry.add("orynx.jwt.public-key-kid", () -> "orynx-key-1");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private WebEndpointProperties webEndpointProperties;

    @Autowired
    private HealthEndpointProperties healthEndpointProperties;

    private String generateValidToken() {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject("admin@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", 1L)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600000L))
                .signWith(TEST_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    @DisplayName("Gateway Actuator policy resists hostile environment overrides")
    void hostileOverridesAreNeutralizedAtRuntime() {
        assertThat(webEndpointProperties.getExposure().getInclude())
                .containsExactly("health")
                .doesNotContain("*", "env", "beans", "mappings");
        assertThat(webEndpointProperties.getDiscovery().isEnabled()).isFalse();
        assertThat(healthEndpointProperties.getShowDetails()).isEqualTo(Show.NEVER);
        assertThat(healthEndpointProperties.getShowComponents()).isEqualTo(Show.NEVER);
        assertThat(healthEndpointProperties.getGroup().get("readiness").getShowDetails()).isEqualTo(Show.NEVER);
        assertThat(healthEndpointProperties.getGroup().get("readiness").getShowComponents()).isEqualTo(Show.NEVER);
    }

    @Test
    @DisplayName("Gateway health probe omits details even under hostile overrides")
    void healthProbeRemainsCleanUnderHostileOverrides() {
        webTestClient.get()
                .uri("/actuator/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.details").doesNotExist()
                .jsonPath("$.components").doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/actuator",
            "/actuator/env",
            "/actuator/env/",
            "//actuator/env",
            "/ACTUATOR/env",
            "/actuator;param=1/env",
            "/actuator/configprops",
            "/actuator/beans",
            "/actuator/mappings",
            "/actuator/heapdump",
            "/actuator/gateway/routes"
    })
    @DisplayName("Sensitive Actuator paths return 404 to authenticated callers even with hostile overrides")
    void sensitiveEndpointsBlockedEvenWhenAuthenticatedUnderOverrides(String path) {
        webTestClient.get()
                .uri(URI.create("http://localhost:" + port + path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + generateValidToken())
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    @DisplayName("POST /actuator/health is rejected when anonymous (401) and blocked when authenticated (404)")
    void nonGetHealthProbeRejectedUnderHostileOverrides() {
        webTestClient.post()
                .uri("/actuator/health")
                .exchange()
                .expectStatus().isUnauthorized();

        webTestClient.post()
                .uri("/actuator/health")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + generateValidToken())
                .exchange()
                .expectStatus().isNotFound();
    }
}
