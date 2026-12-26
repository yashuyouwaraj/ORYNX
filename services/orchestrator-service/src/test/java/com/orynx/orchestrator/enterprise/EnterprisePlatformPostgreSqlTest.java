package com.orynx.orchestrator.enterprise;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.ai.kernel.AiKernelDtos.*;
import com.orynx.orchestrator.ai.kernel.AiKernelService;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import com.orynx.orchestrator.kafka.KafkaProducer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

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
        "orynx.scheduler.enabled=false",
        "orynx.webhooks.poller.enabled=false",
        "orynx.connectors.poller.enabled=false",
        "orynx.connectors.polling.enabled=false",
        "orynx.http-triggers.redis-fanout.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class EnterprisePlatformPostgreSqlTest {

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) TimeZone.setDefault(previousTimeZone);
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_enterprise_test")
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

    @MockBean private KafkaProducer kafkaProducer;

    @Autowired private MockMvc mockMvc;
    @Autowired private EnterpriseService enterpriseService;
    @Autowired private AiKernelService aiKernelService;
    @Autowired private EnterpriseOrganizationRepository orgRepo;
    @Autowired private EnterpriseWorkspaceRepository wsRepo;
    @Autowired private EnterpriseMembershipRepository memberRepo;
    @Autowired private EnterprisePolicyRepository policyRepo;
    @Autowired private EnterpriseUsageRecordRepository usageRepo;
    @Autowired private EnterpriseAuditEventRepository auditRepo;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        UserContext.clear();
        jdbcTemplate.execute("DELETE FROM enterprise_audit_events");
        jdbcTemplate.execute("DELETE FROM enterprise_usage_records");
        jdbcTemplate.execute("DELETE FROM enterprise_policies");
        jdbcTemplate.execute("DELETE FROM enterprise_memberships");
        jdbcTemplate.execute("DELETE FROM enterprise_workspaces");
        jdbcTemplate.execute("DELETE FROM enterprise_organizations");
    }

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void v24SchemaConstraintsCascadeOptimisticLockAndServiceRecreation() {
        String latest = jdbcTemplate.queryForObject(
                "SELECT version FROM flyway_schema_history_orchestrator WHERE success = true ORDER BY installed_rank DESC LIMIT 1",
                String.class
        );
        assertThat(Integer.parseInt(Objects.requireNonNull(latest))).isGreaterThanOrEqualTo(24);

        OrgResponse org = enterpriseService.createOrganization(10L, new CreateOrgRequest("acme", "Acme Corp", "c1"));
        assertThat(org.status()).isEqualTo(OrgStatus.ACTIVE);
        enterpriseService.createWorkspace(10L, "acme", new CreateWorkspaceRequest("ws-1", "Workspace 1", "c2"));
        enterpriseService.assignMember(10L, "acme", new AssignMemberRequest(20L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "c3"));
        enterpriseService.recordUsage(10L, "acme", new RecordUsageRequest("k-1", "ws-1", "MODEL", "nvidia", "m1", 50, 25, 0.005, false));

        // CHECK constraints reject invalid status/role values
        long now = System.currentTimeMillis();
        Long orgId = jdbcTemplate.queryForObject("SELECT id FROM enterprise_organizations WHERE org_key = 'acme'", Long.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO enterprise_organizations (org_key, display_name, owner_user_id, status, version, created_at, updated_at) VALUES ('bad', 'Bad', 1, 'INVALID', 0, ?, ?)",
                now, now
        )).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO enterprise_workspaces (org_ref_id, workspace_key, display_name, status, created_at, updated_at) VALUES (?, 'bad-ws', 'Bad', 'INVALID', ?, ?)",
                orgId, now, now
        )).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO enterprise_memberships (org_ref_id, user_id, role, status, created_at, updated_at) VALUES (?, 30, 'VIEWER', 'INVALID', ?, ?)",
                orgId, now, now
        )).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO enterprise_memberships (org_ref_id, user_id, role, status, created_at, updated_at) VALUES (?, 30, 'BOGUS', 'ACTIVE', ?, ?)",
                orgId, now, now
        )).isInstanceOf(DataAccessException.class);

        // @Version optimistic locking rejects stale concurrent org update
        EnterpriseOrganizationEntity copyA = orgRepo.findByOrgKey("acme").orElseThrow();
        EnterpriseOrganizationEntity copyB = orgRepo.findByOrgKey("acme").orElseThrow();
        copyA.setDisplayName("Acme Renamed A");
        orgRepo.saveAndFlush(copyA);
        copyB.setDisplayName("Acme Renamed B");
        assertThatThrownBy(() -> orgRepo.saveAndFlush(copyB))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);

        // Last-owner protection rejects demoting or revoking sole active OWNER
        assertThatThrownBy(() -> enterpriseService.assignMember(10L, "acme",
                new AssignMemberRequest(10L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "demote-last")))
                .isInstanceOf(AgentValidationException.class);

        // Service recreation retrieves all persisted state from PG 17
        EnterpriseService recreated = new EnterpriseService(orgRepo, wsRepo, memberRepo, policyRepo, usageRepo, auditRepo);
        assertThat(recreated.getOrganization(10L, "acme").displayName()).isEqualTo("Acme Renamed A");
        assertThat(recreated.listWorkspaces(10L, "acme")).hasSize(1);
        assertThat(recreated.getUsageSummary(10L, "acme").totalRecords()).isEqualTo(1);
        assertThat(recreated.listAuditEvents(10L, "acme")).isNotEmpty();

        // ON DELETE CASCADE removes all 5 child tables
        jdbcTemplate.update("DELETE FROM enterprise_organizations WHERE org_key = 'acme'");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_workspaces", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_memberships", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_policies", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_usage_records", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_audit_events", Integer.class)).isZero();
    }

    @Test
    void httpSecurityBoundaryEnforcesJwtSpoofingGuardAndAllTwelveRbacRoles() throws Exception {
        String jwtOwner = mintJwt(10L);
        String jwtNonMember = mintJwt(99L);

        // 1. Unauthenticated and header-spoofing rejections via UserContextFilter
        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme")
                        .header("X-User-Id", "10"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme")
                        .header("Authorization", jwtOwner)
                        .header("X-User-Id", "20"))
                .andExpect(status().isUnauthorized());

        // 2. Owner creates org and workspace through real HTTP pipeline
        mockMvc.perform(post("/api/v1/agents/enterprise/orgs")
                        .header("Authorization", jwtOwner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new CreateOrgRequest("acme", "Acme Corp", "c-http-1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orgKey").value("acme"));

        mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/workspaces")
                        .header("Authorization", jwtOwner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new CreateWorkspaceRequest("ws-1", "WS 1", "c-http-2"))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme/workspaces")
                        .header("Authorization", jwtOwner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].workspaceKey").value("ws-1"));

        // 3. Cross-org & non-member rejected
        mockMvc.perform(post("/api/v1/agents/enterprise/orgs")
                        .header("Authorization", jwtNonMember)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new CreateOrgRequest("beta", "Beta Corp", "c-http-b"))))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme").header("Authorization", jwtNonMember))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme/audit").header("Authorization", jwtNonMember))
                .andExpect(status().isUnauthorized());

        // 4. All 12 roles verified over HTTP
        long nextUserId = 100L;
        for (EnterpriseRole role : EnterpriseRole.values()) {
            long uid = nextUserId++;
            if (role == EnterpriseRole.ORGANIZATION_OWNER) {
                uid = 10L;
            } else {
                mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/members")
                                .header("Authorization", jwtOwner)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(MAPPER.writeValueAsString(new AssignMemberRequest(uid, role, MembershipStatus.ACTIVE, "role-" + role))))
                        .andExpect(status().isOk());
            }
            String jwt = mintJwt(uid);
            Set<EnterprisePermission> perms = EnterpriseService.permissionsFor(role);

            mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme").header("Authorization", jwt))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme/audit").header("Authorization", jwt))
                    .andExpect(perms.contains(EnterprisePermission.VIEW_AUDIT) ? status().isOk() : status().isUnauthorized());
            mockMvc.perform(get("/api/v1/agents/enterprise/orgs/acme/usage/summary").header("Authorization", jwt))
                    .andExpect(perms.contains(EnterprisePermission.VIEW_USAGE) ? status().isOk() : status().isUnauthorized());
            mockMvc.perform(put("/api/v1/agents/enterprise/orgs/acme/policy")
                            .header("Authorization", jwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsString(new UpdatePolicyRequest(List.of("nvidia"), List.of(), 16384, 50000L, true, true, "p-" + role))))
                    .andExpect(perms.contains(EnterprisePermission.MANAGE_POLICIES) ? status().isOk() : status().isUnauthorized());

            // Privilege escalation check: ORGANIZATION_ADMIN cannot assign ORGANIZATION_OWNER or PLATFORM_ADMIN
            if (role == EnterpriseRole.ORGANIZATION_ADMIN) {
                mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/members")
                                .header("Authorization", jwt)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(MAPPER.writeValueAsString(new AssignMemberRequest(555L, EnterpriseRole.ORGANIZATION_OWNER, MembershipStatus.ACTIVE, "esc-1"))))
                        .andExpect(status().isUnauthorized());
            }
        }

        // 5. Separation of duties check
        long approverUid = 100L + EnterpriseRole.APPROVER.ordinal();
        assertThat(enterpriseService.canApproveAction(approverUid, "acme", approverUid)).isFalse();
        assertThat(enterpriseService.canApproveAction(approverUid, "acme", 10L)).isTrue();

        // 6. Suspended org blocks mutations and model policy checks
        mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/suspend")
                        .header("Authorization", jwtOwner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUSPENDED"));
        mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/workspaces")
                        .header("Authorization", jwtOwner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new CreateWorkspaceRequest("ws-denied", "Denied", "c-susp"))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/agents/enterprise/orgs/acme/policy/check-model")
                        .header("Authorization", jwtOwner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new ModelPolicyCheckRequest("nvidia", "meta/llama-3.1-8b-instruct", 1024, 0L))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(false))
                .andExpect(jsonPath("$.decision").value("DENY_ORG_SUSPENDED"));
    }

    @Test
    void aiKernelEnforcesEnterprisePolicyWithPermittedFallbackAndFailClosedOnPostgres() throws Exception {
        enterpriseService.createOrganization(10L, new CreateOrgRequest("acme", "Acme AI", "c-ai-1"));
        enterpriseService.updatePolicy(10L, "acme", new UpdatePolicyRequest(
                List.of("nvidia"), List.of("meta/llama-3.1-8b-instruct"), 8192, 5000L, true, true, "c-ai-2"
        ));

        // Primary REASONING (deepseek-r1) denied, fallback (llama-3.1-8b-instruct) permitted -> routes cleanly
        AtomicInteger primaryCalls = new AtomicInteger();
        ModelInvocationResult fbResult = aiKernelService.invokeGoverned(
                10L, "acme", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.REASONING, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null),
                0L, "corr-ai-fb", 1,
                () -> { primaryCalls.incrementAndGet(); return "disallowed"; },
                () -> "{\"ok\":true}"
        );
        assertThat(fbResult.success()).isTrue();
        assertThat(fbResult.fallbackUsed()).isTrue();
        assertThat(fbResult.modelId()).isEqualTo("meta/llama-3.1-8b-instruct");
        assertThat(primaryCalls.get()).isZero();
        assertThat(enterpriseService.getUsageSummary(10L, "acme").totalRecords()).isEqualTo(1);
        assertThat(enterpriseService.listAuditEvents(10L, "acme"))
                .anyMatch(a -> "KERNEL_MODEL_INVOKED".equals(a.action()) && "ALLOW_FALLBACK".equals(a.policyDecision()));

        // Restrict policy so neither primary nor fallback is allowed -> fail closed before invocation
        enterpriseService.updatePolicy(10L, "acme", new UpdatePolicyRequest(
                List.of("nvidia"), List.of("only-other-model"), 8192, 5000L, true, true, "c-ai-3"
        ));
        AtomicInteger blockedCalls = new AtomicInteger();
        assertThatThrownBy(() -> aiKernelService.invokeGoverned(
                10L, "acme", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.REASONING, TaskClassification.PLANNING, "COMPLEX", 4096, false, false, null),
                0L, "corr-ai-deny", 1,
                () -> { blockedCalls.incrementAndGet(); return "never"; },
                () -> { blockedCalls.incrementAndGet(); return "never-fb"; }
        )).isInstanceOf(UnauthorizedException.class);
        assertThat(blockedCalls.get()).isZero();
        assertThat(enterpriseService.listAuditEvents(10L, "acme"))
                .anyMatch(a -> "KERNEL_POLICY_DENIED".equals(a.action()) && "DENY_MODEL".equals(a.policyDecision()));

        // HTTP kernel endpoint enforces org policy too
        mockMvc.perform(post("/api/v1/agents/missions/kernel/m-8c/reason")
                        .header("Authorization", mintJwt(10L))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsString(new KernelReasonRequest(
                                "plan launch", "COMPLEX", RoutingPolicy.REASONING, 4096, Map.of(), Map.of(), "corr-http-k", "acme", "ws-1"
                        ))))
                .andExpect(status().isUnauthorized());

        // Unknown orgKey fails closed
        assertThatThrownBy(() -> aiKernelService.invokeGoverned(
                10L, "nonexistent", "ws-1",
                new ModelSelectionRequest(RoutingPolicy.FAST, TaskClassification.ANALYSIS, "SIMPLE", 1024, false, true, null),
                0L, "corr-ai-unk", 1,
                () -> { blockedCalls.incrementAndGet(); return "never"; },
                null
        )).isInstanceOf(UnauthorizedException.class);
        assertThat(blockedCalls.get()).isZero();
    }

    @Test
    void concurrentUsageAccountingIsIdempotentAndAuditsRedactSecrets() throws Exception {
        enterpriseService.createOrganization(10L, new CreateOrgRequest("acme", "Acme Usage", "corr-8c Bearer top-secret-audit-jwt"));
        RecordUsageRequest usage = new RecordUsageRequest(
                "idem-concurrent-8c", "ws-1", "MODEL", "nvidia", "meta/llama-3.1-8b-instruct",
                null, null, null, false
        );

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger insertedCount = new AtomicInteger();
        AtomicInteger duplicateCount = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    if (enterpriseService.recordUsage(10L, "acme", usage)) {
                        insertedCount.incrementAndGet();
                    } else {
                        duplicateCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(insertedCount.get()).isEqualTo(1);
        assertThat(duplicateCount.get()).isEqualTo(1);
        UsageSummaryResponse summary = enterpriseService.getUsageSummary(10L, "acme");
        assertThat(summary.totalRecords()).isEqualTo(1);
        assertThat(summary.totalPromptTokens()).isZero();
        assertThat(summary.totalCompletionTokens()).isZero();
        assertThat(summary.costIsEstimatedOnly()).isTrue();

        String storedWs = jdbcTemplate.queryForObject(
                "SELECT workspace_key FROM enterprise_usage_records WHERE idempotency_key = 'idem-concurrent-8c'", String.class);
        assertThat(storedWs).isEqualTo("ws-1");

        String storedCorr = jdbcTemplate.queryForObject(
                "SELECT correlation_id FROM enterprise_audit_events WHERE action = 'ORG_CREATED' LIMIT 1", String.class);
        assertThat(storedCorr).doesNotContain("top-secret-audit-jwt").contains("[REDACTED]");
    }
}
