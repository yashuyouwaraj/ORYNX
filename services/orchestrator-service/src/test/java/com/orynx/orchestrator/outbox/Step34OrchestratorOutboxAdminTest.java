package com.orynx.orchestrator.outbox;

import com.orynx.orchestrator.common.exception.GlobalExceptionHandler;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class Step34OrchestratorOutboxAdminTest {

    private static final String SECRET = "step34-test-jwt-secret-at-least-32-bytes-long!!";

    private OrchestratorOutboxRepository outboxRepository;
    private OutboxReplayService replayService;
    private OutboxProperties properties;
    private OrchestratorJwtService jwtService;
    private MockMvc mockMvc;

    private static final java.security.KeyPair KEY_PAIR = generateRsa();

    private static java.security.KeyPair generateRsa() {
        try {
            java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() {
        outboxRepository = mock(OrchestratorOutboxRepository.class);
        replayService = mock(OutboxReplayService.class);
        properties = new OutboxProperties();
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + java.util.Base64.getEncoder().encodeToString(KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        jwtService = new OrchestratorJwtService(
                new com.orynx.orchestrator.common.security.OrchestratorJwksKeyResolver(
                        null, "localhost", 300, 10, pubPem, "orynx-key-1", null),
                null
        );
        OrchestratorOutboxAdminService adminService =
                new OrchestratorOutboxAdminService(outboxRepository, replayService, properties);
        OrchestratorOutboxAdminController controller =
                new OrchestratorOutboxAdminController(adminService, jwtService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void security_enforces401And403AndIgnoresSpoofedHeaders() throws Exception {
        // 1. Missing token -> 401
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary"))
                .andExpect(status().isUnauthorized());

        // 2. Invalid/forged token -> 401
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer forged.jwt.token"))
                .andExpect(status().isUnauthorized());

        // 3. Expired token -> 401
        String expiredAdmin = signToken(1L, "admin@orynx.local", "ADMIN", -60_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredAdmin))
                .andExpect(status().isUnauthorized());

        // 4. Valid USER token even with spoofed X-Role: ADMIN -> 403
        String userToken = signToken(2L, "user@orynx.local", "USER", 60_000L);
        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + userToken)
                        .header("X-Role", "ADMIN")
                        .header("X-User-Id", "1"))
                .andExpect(status().isForbidden());
    }

    @Test
    @SuppressWarnings("unchecked")
    void summaryAndEvents_returnBoundedRedactedPayloadFreeDtos() throws Exception {
        String adminToken = signToken(7L, "ops@orynx.local", "ADMIN", 60_000L);

        when(outboxRepository.countByStatus(OutboxEventStatus.PENDING)).thenReturn(2L);
        when(outboxRepository.countByStatus(OutboxEventStatus.CLAIMED)).thenReturn(1L);
        when(outboxRepository.countByStatus(OutboxEventStatus.RETRY_WAIT)).thenReturn(0L);
        when(outboxRepository.countByStatus(OutboxEventStatus.PUBLISHED)).thenReturn(10L);
        when(outboxRepository.countByStatus(OutboxEventStatus.DEAD_LETTERED)).thenReturn(1L);
        when(outboxRepository.findOldestCreatedAtByStatusIn(anyList())).thenReturn(Instant.now().minusSeconds(15));

        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/summary")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("orchestrator-service"))
                .andExpect(jsonPath("$.pendingCount").value(2))
                .andExpect(jsonPath("$.deadLetteredCount").value(1))
                .andExpect(jsonPath("$.writeEnabled").value(true))
                .andExpect(jsonPath("$.relayEnabled").value(true));

        OrchestratorOutboxEvent row = OrchestratorOutboxEvent.builder()
                .id(42L)
                .eventId("evt-dlq-42")
                .aggregateType("WORKFLOW")
                .aggregateId("100")
                .eventType("WorkflowExecutionRequestEvent")
                .topic("workflow-execution")
                .payloadJson("{\"secret\":\"TOP_SECRET_PAYLOAD\"}")
                .headersJson("{\"Authorization\":\"Bearer secret-header\"}")
                .status(OutboxEventStatus.DEAD_LETTERED)
                .attemptCount(10)
                .maxAttempts(10)
                .replayCount(0)
                .lastError("Kafka error with Bearer superSecretToken12345")
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        when(outboxRepository.findAll(any(Specification.class), pageableCaptor.capture()))
                .thenReturn(new PageImpl<>(List.of(row)));

        String body = mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/events")
                        .param("status", "DEAD_LETTERED")
                        .param("size", "999")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].eventId").value("evt-dlq-42"))
                .andExpect(jsonPath("$.content[0].payloadJson").doesNotExist())
                .andExpect(jsonPath("$.content[0].headersJson").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(100);
        assertThat(body).doesNotContain("TOP_SECRET_PAYLOAD");
        assertThat(body).doesNotContain("superSecretToken12345");
    }

    @Test
    void replay_derivesOperatorFromJwtAndMaps400_404_409() throws Exception {
        String adminToken = signToken(99L, "sre@orynx.local", "ADMIN", 60_000L);

        // 1. Blank reason -> 400
        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/evt-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // 2. Success -> 200 and initiatedBy derived from JWT (caller-supplied initiatedBy ignored!)
        OrchestratorOutboxReplayAudit savedAudit = OrchestratorOutboxReplayAudit.builder()
                .id(1L).outboxEventId(5L).eventId("evt-1").replaySequence(1)
                .replayedAt(Instant.now()).initiatedBy("admin:99:sre@orynx.local")
                .reason("broker recovered").previousStatus(OutboxEventStatus.DEAD_LETTERED)
                .resultingStatus(OutboxEventStatus.PENDING).build();
        when(replayService.replayDeadLetteredEvent(eq("evt-1"), eq("admin:99:sre@orynx.local"), eq("broker recovered")))
                .thenReturn(savedAudit);
        when(outboxRepository.findByEventId("evt-1")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/evt-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"broker recovered\",\"initiatedBy\":\"spoofed-actor\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initiatedBy").value("admin:99:sre@orynx.local"))
                .andExpect(jsonPath("$.replaySequence").value(1));

        // 3. Unknown event -> 404
        when(replayService.replayDeadLetteredEvent(eq("missing-evt"), anyString(), anyString()))
                .thenThrow(new IllegalArgumentException("Outbox event not found for eventId=missing-evt"));
        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/missing-evt/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isNotFound());

        // 4. Non-DEAD_LETTERED -> 409 Conflict
        when(replayService.replayDeadLetteredEvent(eq("pending-evt"), anyString(), anyString()))
                .thenThrow(new IllegalStateException("Only DEAD_LETTERED outbox events can be replayed"));
        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/pending-evt/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"check\"}"))
                .andExpect(status().isConflict());

        // 5. Malformed JSON and non-numeric page -> 400 Bad Request (AUD-003)
        mockMvc.perform(post("/api/v1/admin/outbox/orchestrator/events/evt-1/replay")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Malformed request body"));

        mockMvc.perform(get("/api/v1/admin/outbox/orchestrator/events")
                        .param("page", "notANumber")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Invalid parameter value for 'page'"));
    }

    private String signToken(Long userId, String email, String role, long ttlMs) {
        return Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(java.util.UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .claim("userId", userId)
                .claim("role", role)
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + ttlMs))
                .signWith(KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }
}
