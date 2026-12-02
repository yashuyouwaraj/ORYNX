package com.orynx.orchestrator.capability;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class CapabilityRegistryPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_cap_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        String publicPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(RSA_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> publicPem);
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    private String mintJwt(long userId, String role) {
        return Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", role))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void capabilityLifecycleAuthorizationValidationAndVersioning() throws Exception {
        String adminToken = "Bearer " + mintJwt(1L, "ADMIN");
        String userToken = "Bearer " + mintJwt(2L, "USER");

        String registerV120 = """
                {
                  "capabilityKey": "http.request",
                  "version": "1.2.0",
                  "displayName": "HTTP Request",
                  "description": "Outbound HTTP call capability",
                  "category": "INTEGRATION",
                  "executionType": "HTTP_CALL",
                  "inputSchemaJson": "{\\"type\\":\\"object\\"}",
                  "outputSchemaJson": "{\\"type\\":\\"object\\"}",
                  "metadataJson": "{\\"owner\\":\\"platform\\"}"
                }
                """;

        // Unauthenticated register -> 401
        mockMvc.perform(post("/api/v1/capabilities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerV120))
                .andExpect(status().isUnauthorized());

        // Non-admin USER register -> 403
        mockMvc.perform(post("/api/v1/capabilities")
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerV120))
                .andExpect(status().isForbidden());

        // Admin register 1.2.0 -> 201
        mockMvc.perform(post("/api/v1/capabilities")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerV120))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.capabilityKey").value("http.request"))
                .andExpect(jsonPath("$.version").value("1.2.0"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.createdByUserId").value(1));

        // Duplicate (key, version) -> 409
        mockMvc.perform(post("/api/v1/capabilities")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerV120))
                .andExpect(status().isConflict());

        // Invalid secret syntax in schema -> 400
        String invalidSecretPayload = """
                {
                  "capabilityKey": "http.bad",
                  "version": "1.0.0",
                  "displayName": "Bad",
                  "category": "INTEGRATION",
                  "executionType": "HTTP_CALL",
                  "inputSchemaJson": "{\\"default\\":\\"{{secret:KEY}}\\"}"
                }
                """;
        mockMvc.perform(post("/api/v1/capabilities")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidSecretPayload))
                .andExpect(status().isBadRequest());

        // Register 1.10.0 -> semver latest must pick 1.10.0 over 1.2.0
        String registerV1100 = """
                {
                  "capabilityKey": "http.request",
                  "version": "1.10.0",
                  "displayName": "HTTP Request v1.10",
                  "category": "INTEGRATION",
                  "executionType": "HTTP_CALL"
                }
                """;
        mockMvc.perform(post("/api/v1/capabilities")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerV1100))
                .andExpect(status().isCreated());

        // Authenticated USER can retrieve & list
        mockMvc.perform(get("/api/v1/capabilities/http.request")
                        .header("Authorization", userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("1.10.0"));

        mockMvc.perform(get("/api/v1/capabilities/http.request/versions/1.2.0")
                        .header("Authorization", userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("1.2.0"));

        mockMvc.perform(get("/api/v1/capabilities")
                        .header("Authorization", userToken)
                        .param("status", "ACTIVE")
                        .param("category", "INTEGRATION")
                        .param("q", "http.req"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));

        // Non-admin USER cannot deprecate -> 403
        mockMvc.perform(post("/api/v1/capabilities/http.request/versions/1.10.0/deprecate")
                        .header("Authorization", userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Superseded\"}"))
                .andExpect(status().isForbidden());

        // Admin deprecates 1.10.0 -> 200 DEPRECATED; latest active falls back to 1.2.0
        mockMvc.perform(post("/api/v1/capabilities/http.request/versions/1.10.0/deprecate")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Superseded by 2.0.0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DEPRECATED"))
                .andExpect(jsonPath("$.deprecatedReason").value("Superseded by 2.0.0"))
                .andExpect(jsonPath("$.deprecatedAt").isNumber());

        // Re-deprecating -> 409
        mockMvc.perform(post("/api/v1/capabilities/http.request/versions/1.10.0/deprecate")
                        .header("Authorization", adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Again\"}"))
                .andExpect(status().isConflict());

        // Latest active is now 1.2.0
        mockMvc.perform(get("/api/v1/capabilities/http.request")
                        .header("Authorization", userToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("1.2.0"));
    }
}
