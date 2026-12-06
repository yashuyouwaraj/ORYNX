package com.orynx.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.exception.GlobalExceptionHandler;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.service.MemoryService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_memory",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.jwt.revocation.enabled=false",
        "orynx.internal.service-auth-token=test-internal-service-secret-32chars"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class MemoryServicePostgreSqlTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("orynx_memory_test")
            .withUsername("orynx")
            .withPassword("orynx");

    private static RSAPrivateKey privateKey;
    private static String publicKeyPem;
    private static final String KID = "mem-test-k1";
    private static final String INTERNAL_TOKEN = "test-internal-service-secret-32chars";

    @BeforeAll
    static void initKeys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        privateKey = (RSAPrivateKey) kp.getPrivate();
        publicKeyPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    @DynamicPropertySource
    static void configureProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("orynx.jwt.public-key-pem", () -> publicKeyPem);
        registry.add("orynx.jwt.public-key-kid", () -> KID);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MemoryEntryRepository memoryRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ScopeOwnershipVerifier ownershipVerifier;

    @BeforeEach
    void cleanDb() {
        memoryRepository.deleteAll();
    }

    private String issueToken(Long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", KID)
                .setSubject("user" + userId + "@orynx.test")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setId(UUID.randomUUID().toString())
                .claim("userId", userId)
                .setIssuedAt(Date.from(Instant.now().minusSeconds(5)))
                .setExpiration(Date.from(Instant.now().plusSeconds(600)))
                .signWith(privateKey, SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void crudLookupListTenantIsolationAndOptimisticLocking() throws Exception {
        String token1 = issueToken(101L);
        String token2 = issueToken(202L);

        // Create ORG memory -> 201
        Map<String, Object> createReq = Map.of(
                "scope", "ORG",
                "memoryKey", "deploy.region",
                "value", Map.of("primary", "us-east-1"),
                "tags", List.of("infra", "prod")
        );
        MvcResult createRes = mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scopeKey").value("default"))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.value.primary").value("us-east-1"))
                .andReturn();

        long id = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // Update with wrong expectedVersion -> 409
        Map<String, Object> conflictReq = Map.of(
                "scope", "ORG",
                "memoryKey", "deploy.region",
                "value", Map.of("primary", "eu-west-1"),
                "expectedVersion", 99
        );
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(conflictReq)))
                .andExpect(status().isConflict());

        // Update with matching expectedVersion=0 -> 200, version=1
        Map<String, Object> updateReq = Map.of(
                "scope", "ORG",
                "memoryKey", "deploy.region",
                "value", Map.of("primary", "eu-west-1"),
                "tags", List.of("infra"),
                "expectedVersion", 0
        );
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(updateReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.value.primary").value("eu-west-1"));

        // Lookup & List by prefix/tag for owner
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", "Bearer " + token1)
                        .param("scope", "ORG")
                        .param("memoryKey", "deploy.region"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id));

        mockMvc.perform(get("/api/v1/memory")
                        .header("Authorization", "Bearer " + token1)
                        .param("scope", "ORG")
                        .param("keyPrefix", "deploy.")
                        .param("tag", "infra"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        // Cross-tenant isolation -> 404 on getById, lookup, delete
        mockMvc.perform(get("/api/v1/memory/" + id).header("Authorization", "Bearer " + token2))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", "Bearer " + token2)
                        .param("scope", "ORG")
                        .param("memoryKey", "deploy.region"))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v1/memory/" + id).header("Authorization", "Bearer " + token2))
                .andExpect(status().isNotFound());

        // Owner delete -> 204
        mockMvc.perform(delete("/api/v1/memory/" + id).header("Authorization", "Bearer " + token1))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/memory/" + id).header("Authorization", "Bearer " + token1))
                .andExpect(status().isNotFound());
    }

    @Test
    void enforcesScopeOwnershipSecretRejectionValidationBoundsAndTtlFiltering() throws Exception {
        String token = issueToken(101L);

        // Unowned WORKFLOW scope -> 404
        when(ownershipVerifier.ownsWorkflow(eq(101L), eq(999L), anyString())).thenReturn(false);
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "WORKFLOW", "scopeKey", "999", "memoryKey", "k1", "value", "v1"))))
                .andExpect(status().isNotFound());

        // Secret placeholder, sensitive key, and raw Bearer token rejected -> 400
        for (Object badValue : List.of(
                "{{secret:DB_PASS}}",
                Map.of("x-api-key", "abc"),
                "Bearer eyJhbGciOiJSUzI1NiJ9.payload123.signature123"
        )) {
            mockMvc.perform(put("/api/v1/memory")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "scope", "ORG", "memoryKey", "bad", "value", badValue))))
                    .andExpect(status().isBadRequest());
        }

        // Nesting depth > 6 rejected -> 400
        Map<String, Object> deep = Map.of("a", Map.of("b", Map.of("c", Map.of("d", Map.of("e", Map.of("f", Map.of("g", "too-deep")))))));
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "deep", "value", deep))))
                .andExpect(status().isBadRequest());

        // Expired entry hidden from getById, lookup, and list
        long now = System.currentTimeMillis();
        MemoryEntry expired = memoryRepository.saveAndFlush(MemoryEntry.builder()
                .userId(101L)
                .scope(MemoryScope.ORG)
                .scopeKey("default")
                .memoryKey("ephemeral")
                .valueJson("\"old\"")
                .expiresAt(now - 5_000L)
                .createdAt(now - 10_000L)
                .updatedAt(now - 10_000L)
                .build());

        mockMvc.perform(get("/api/v1/memory/" + expired.getId()).header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory/lookup")
                        .header("Authorization", "Bearer " + token)
                        .param("scope", "ORG")
                        .param("memoryKey", "ephemeral"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/memory").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void internalSnapshotEnforcesServiceAuthPrecedenceAndBounds() throws Exception {
        long now = System.currentTimeMillis();
        // Seed ORG < WORKFLOW < AGENT < EXECUTION entries for user 50
        memoryRepository.saveAllAndFlush(List.of(
                entry(50L, MemoryScope.ORG, "default", "shared", "\"from-org\"", now),
                entry(50L, MemoryScope.ORG, "default", "orgOnly", "\"org-val\"", now),
                entry(50L, MemoryScope.WORKFLOW, "10", "shared", "\"from-workflow\"", now),
                entry(50L, MemoryScope.WORKFLOW, "10", "wfOnly", "\"wf-val\"", now),
                entry(50L, MemoryScope.AGENT, "planner", "shared", "\"from-agent\"", now),
                entry(50L, MemoryScope.AGENT, "planner", "agentOnly", "\"agent-val\"", now),
                entry(50L, MemoryScope.AGENT, "disabled-agent", "secretAgent", "\"should-not-appear\"", now),
                entry(50L, MemoryScope.EXECUTION, "500", "shared", "\"from-execution\"", now),
                entry(50L, MemoryScope.EXECUTION, "500", "execOnly", "\"exec-val\"", now),
                // Different tenant must never leak
                entry(999L, MemoryScope.ORG, "default", "otherTenant", "\"leak\"", now)
        ));

        when(ownershipVerifier.ownsExecution(eq(50L), eq(500L), eq(10L), any())).thenReturn(true);
        when(ownershipVerifier.ownsAgent(eq(50L), eq("planner"), eq(true), any())).thenReturn(true);
        when(ownershipVerifier.ownsAgent(eq(50L), eq("disabled-agent"), eq(true), any())).thenReturn(false);

        Map<String, Object> snapReq = Map.of(
                "userId", 50L,
                "workflowId", 10L,
                "executionId", 500L,
                "agentKeys", List.of("planner", "disabled-agent")
        );

        // Missing/wrong X-Service-Auth -> 401
        mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(snapReq)))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(snapReq)))
                .andExpect(status().isUnauthorized());

        // Missing userId -> 400
        mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workflowId\":10}"))
                .andExpect(status().isBadRequest());

        // Valid internal call -> strict precedence EXECUTION > AGENT > WORKFLOW > ORG
        MvcResult res = mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(snapReq)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(body.path("memory").path("shared").asText()).isEqualTo("from-execution");
        assertThat(body.path("memory").path("execOnly").asText()).isEqualTo("exec-val");
        assertThat(body.path("memory").path("wfOnly").asText()).isEqualTo("wf-val");
        assertThat(body.path("memory").path("orgOnly").asText()).isEqualTo("org-val");
        assertThat(body.path("memory").has("otherTenant")).isFalse();

        // AGENT key "shared" excluded because EXECUTION defined it; "agentOnly" included; disabled-agent excluded
        assertThat(body.path("agentMemories").path("planner").has("shared")).isFalse();
        assertThat(body.path("agentMemories").path("planner").path("agentOnly").asText()).isEqualTo("agent-val");
        assertThat(body.path("agentMemories").has("disabled-agent")).isFalse();

        // Bounds check: seed 70 ORG entries and verify combined snapshot caps at 64
        memoryRepository.deleteAll();
        List<MemoryEntry> bulk = new ArrayList<>();
        for (int i = 0; i < 70; i++) {
            bulk.add(entry(50L, MemoryScope.ORG, "default", "k" + i, "\"v" + i + "\"", now + i));
        }
        memoryRepository.saveAllAndFlush(bulk);

        MvcResult boundedRes = mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":50,\"workflowId\":10}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode boundedBody = objectMapper.readTree(boundedRes.getResponse().getContentAsString());
        assertThat(boundedBody.path("memory").size()).isEqualTo(64);
    }

    @Test
    void snapshotEnforces32KbByteLimitWithBoundaryCase() throws Exception {
        long now = System.currentTimeMillis();
        // Three 11,000-byte ORG entries: first two (~22 KB) fit inside 32,768 bytes, third (~33 KB total) is skipped,
        // while a small fourth entry still fits inside the remaining budget.
        String chunk = "a".repeat(11_000);
        memoryRepository.saveAllAndFlush(List.of(
                entry(60L, MemoryScope.ORG, "default", "big1", "\"" + chunk + "\"", now + 40),
                entry(60L, MemoryScope.ORG, "default", "big2", "\"" + chunk + "\"", now + 30),
                entry(60L, MemoryScope.ORG, "default", "big3", "\"" + chunk + "\"", now + 20),
                entry(60L, MemoryScope.ORG, "default", "small", "\"fits\"", now + 10)
        ));

        MvcResult res = mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", INTERNAL_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":60,\"workflowId\":10}"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode mem = objectMapper.readTree(res.getResponse().getContentAsString()).path("memory");
        assertThat(mem.has("big1")).isTrue();
        assertThat(mem.has("big2")).isTrue();
        assertThat(mem.has("big3")).isFalse();
        assertThat(mem.path("small").asText()).isEqualTo("fits");
    }

    @Test
    void enforcesValueSizeTagCountTtlRulesPemAndUrlCredentials() throws Exception {
        String token = issueToken(101L);

        // Value > 16 KB -> 400
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "oversized", "value", "x".repeat(MemoryService.MAX_VALUE_BYTES + 10)))))
                .andExpect(status().isBadRequest());

        // Tags > 16 -> 400
        List<String> tooManyTags = new ArrayList<>();
        for (int i = 0; i < MemoryService.MAX_TAGS + 1; i++) {
            tooManyTags.add("t" + i);
        }
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "tags", "value", "ok", "tags", tooManyTags))))
                .andExpect(status().isBadRequest());

        // ttlSeconds + expiresAt mutual exclusion -> 400
        long futureTs = System.currentTimeMillis() + 60_000L;
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "ttl-both", "value", "ok",
                                "ttlSeconds", 60, "expiresAt", futureTs))))
                .andExpect(status().isBadRequest());

        // ttlSeconds out of range (0 and > MAX_TTL_SECONDS) -> 400
        for (long badTtl : List.of(0L, MemoryService.MAX_TTL_SECONDS + 1L)) {
            mockMvc.perform(put("/api/v1/memory")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "scope", "ORG", "memoryKey", "ttl-range", "value", "ok", "ttlSeconds", badTtl))))
                    .andExpect(status().isBadRequest());
        }

        // Past expiresAt -> 400
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "past-exp", "value", "ok",
                                "expiresAt", System.currentTimeMillis() - 10_000L))))
                .andExpect(status().isBadRequest());

        // PEM private key and URL credentials rejected -> 400
        for (String secretVal : List.of(
                "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\n-----END RSA PRIVATE KEY-----",
                "https://admin:supersecret@db.internal.local:5432/orynx"
        )) {
            mockMvc.perform(put("/api/v1/memory")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "scope", "ORG", "memoryKey", "cred-check", "value", secretVal))))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void enforcesAgentExecutionScopeAndProvenanceOwnershipChecks() throws Exception {
        String token = issueToken(101L);

        // Unowned AGENT scope -> 404; owned AGENT scope -> 201
        when(ownershipVerifier.ownsAgent(eq(101L), eq("other-agent"), eq(false), anyString())).thenReturn(false);
        when(ownershipVerifier.ownsAgent(eq(101L), eq("my-agent"), eq(false), anyString())).thenReturn(true);

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "AGENT", "scopeKey", "other-agent", "memoryKey", "k1", "value", "v1"))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "AGENT", "scopeKey", "my-agent", "memoryKey", "k1", "value", "v1"))))
                .andExpect(status().isCreated());

        // Unowned EXECUTION scope -> 404; owned EXECUTION scope -> 201
        when(ownershipVerifier.ownsExecution(eq(101L), eq(777L), isNull(), anyString())).thenReturn(false);
        when(ownershipVerifier.ownsExecution(eq(101L), eq(888L), isNull(), anyString())).thenReturn(true);

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "EXECUTION", "scopeKey", "777", "memoryKey", "k2", "value", "v2"))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "EXECUTION", "scopeKey", "888", "memoryKey", "k2", "value", "v2"))))
                .andExpect(status().isCreated());

        // Provenance: unowned sourceAgentKey / sourceExecutionId -> 404; owned -> 201
        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "prov-bad-agent", "value", "v",
                                "sourceAgentKey", "other-agent"))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "prov-bad-exec", "value", "v",
                                "sourceExecutionId", 777L))))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/memory")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "scope", "ORG", "memoryKey", "prov-ok", "value", "v",
                                "sourceAgentKey", "my-agent", "sourceExecutionId", 888L))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sourceAgentKey").value("my-agent"))
                .andExpect(jsonPath("$.sourceExecutionId").value(888));
    }

    @Test
    void jpaOptimisticLockingRaceTriggersConflictAndMapsToHttp409() {
        long now = System.currentTimeMillis();
        MemoryEntry saved = memoryRepository.saveAndFlush(
                entry(70L, MemoryScope.ORG, "default", "race-key", "\"v0\"", now)
        );
        // Simulate two concurrent readers loading version 0
        MemoryEntry readerA = memoryRepository.findById(saved.getId()).orElseThrow();
        MemoryEntry readerB = memoryRepository.findById(saved.getId()).orElseThrow();

        // Reader A commits version 0 -> 1
        readerA.setValueJson("\"v1\"");
        readerA.setUpdatedAt(now + 10);
        memoryRepository.saveAndFlush(readerA);

        // Reader B attempts to commit stale version 0 -> JPA throws OptimisticLockingFailureException
        readerB.setValueJson("\"v2\"");
        readerB.setUpdatedAt(now + 20);
        assertThatThrownBy(() -> memoryRepository.saveAndFlush(readerB))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Verify GlobalExceptionHandler maps ObjectOptimisticLockingFailureException to 409 Conflict
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        var response = handler.handleConflict(
                new ObjectOptimisticLockingFailureException(MemoryEntry.class, saved.getId())
        );
        assertThat(response.getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void internalUpsertEndpointPersistsRejectsSecretsAndFeedsExecutionSnapshot() throws Exception {
        when(ownershipVerifier.ownsExecution(eq(202L), eq(900L), isNull(), isNull())).thenReturn(true);
        when(ownershipVerifier.ownsExecution(eq(202L), eq(900L), eq(50L), isNull())).thenReturn(true);
        when(ownershipVerifier.ownsAgent(eq(202L), eq("researcher"), eq(false), isNull())).thenReturn(true);

        // Missing X-Service-Auth -> 401
        mockMvc.perform(put("/api/v1/memory/internal/entries")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "userId", 202L, "scope", "EXECUTION", "scopeKey", "900",
                                "memoryKey", "summary", "value", "ok"))))
                .andExpect(status().isUnauthorized());

        // Secret-bearing value -> 400
        mockMvc.perform(put("/api/v1/memory/internal/entries")
                        .header("X-Service-Auth", "test-internal-service-secret-32chars")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "userId", 202L, "scope", "EXECUTION", "scopeKey", "900",
                                "memoryKey", "bad_secret", "value", "{{secret:API_KEY}}"))))
                .andExpect(status().isBadRequest());

        // Valid internal upsert -> 201, then idempotent update -> 200
        mockMvc.perform(put("/api/v1/memory/internal/entries")
                        .header("X-Service-Auth", "test-internal-service-secret-32chars")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "userId", 202L, "scope", "EXECUTION", "scopeKey", "900",
                                "memoryKey", "handoff_note", "value", "step1-done",
                                "sourceAgentKey", "researcher", "sourceExecutionId", 900L))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.memoryKey").value("handoff_note"))
                .andExpect(jsonPath("$.sourceAgentKey").value("researcher"));

        mockMvc.perform(put("/api/v1/memory/internal/entries")
                        .header("X-Service-Auth", "test-internal-service-secret-32chars")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "userId", 202L, "scope", "EXECUTION", "scopeKey", "900",
                                "memoryKey", "handoff_note", "value", "step1-updated",
                                "sourceAgentKey", "researcher", "sourceExecutionId", 900L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value("step1-updated"));

        // Snapshot reflects internal write-back
        mockMvc.perform(post("/api/v1/memory/internal/snapshots")
                        .header("X-Service-Auth", "test-internal-service-secret-32chars")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "userId", 202L, "workflowId", 50L, "executionId", 900L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memory.handoff_note").value("step1-updated"));
    }

    private MemoryEntry entry(Long userId, MemoryScope scope, String scopeKey, String key, String valueJson, long ts) {
        return MemoryEntry.builder()
                .userId(userId)
                .scope(scope)
                .scopeKey(scopeKey)
                .memoryKey(key)
                .valueJson(valueJson)
                .createdAt(ts)
                .updatedAt(ts)
                .build();
    }
}
