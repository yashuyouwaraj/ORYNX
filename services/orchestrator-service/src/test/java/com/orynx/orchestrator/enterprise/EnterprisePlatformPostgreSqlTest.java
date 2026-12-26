package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseDtos.*;
import com.orynx.orchestrator.enterprise.persistence.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
@Testcontainers(disabledWithoutDocker = true)
class EnterprisePlatformPostgreSqlTest {

    private static TimeZone previousTimeZone;
    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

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

    @Autowired private EnterpriseService enterpriseService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        jdbcTemplate.execute("DELETE FROM enterprise_audit_events");
        jdbcTemplate.execute("DELETE FROM enterprise_usage_records");
        jdbcTemplate.execute("DELETE FROM enterprise_policies");
        jdbcTemplate.execute("DELETE FROM enterprise_memberships");
        jdbcTemplate.execute("DELETE FROM enterprise_workspaces");
        jdbcTemplate.execute("DELETE FROM enterprise_organizations");
    }

    @Test
    void v24SchemaConstraintsCascadeIsolationAndUsageIdempotencyWorkOnPostgres17() {
        String latest = jdbcTemplate.queryForObject(
                "SELECT version FROM flyway_schema_history_orchestrator WHERE success = true ORDER BY installed_rank DESC LIMIT 1",
                String.class
        );
        assertThat(Integer.parseInt(Objects.requireNonNull(latest))).isGreaterThanOrEqualTo(24);

        OrgResponse org = enterpriseService.createOrganization(10L, new CreateOrgRequest("acme", "Acme Corp", "c1"));
        assertThat(org.status()).isEqualTo(OrgStatus.ACTIVE);
        enterpriseService.createWorkspace(10L, "acme", new CreateWorkspaceRequest("ws-1", "Workspace 1", "c2"));
        enterpriseService.assignMember(10L, "acme", new AssignMemberRequest(20L, EnterpriseRole.VIEWER, MembershipStatus.ACTIVE, "c3"));

        // Non-member and VIEWER restrictions enforced against persisted DB state
        assertThatThrownBy(() -> enterpriseService.getOrganization(99L, "acme")).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> enterpriseService.listAuditEvents(20L, "acme")).isInstanceOf(UnauthorizedException.class);

        // CHECK constraint rejects invalid role
        long now = System.currentTimeMillis();
        Long orgId = jdbcTemplate.queryForObject("SELECT id FROM enterprise_organizations WHERE org_key = 'acme'", Long.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO enterprise_memberships (org_ref_id, user_id, role, status, created_at, updated_at) VALUES (?, 30, 'BOGUS', 'ACTIVE', ?, ?)",
                orgId, now, now
        )).isInstanceOf(DataAccessException.class);

        // Idempotent usage accounting
        assertThat(enterpriseService.recordUsage(10L, "acme", new RecordUsageRequest("k-1", "ws-1", "MODEL", "nvidia", "m1", 50, 25, 0.005, false))).isTrue();
        assertThat(enterpriseService.recordUsage(10L, "acme", new RecordUsageRequest("k-1", "ws-1", "MODEL", "nvidia", "m1", 50, 25, 0.005, false))).isFalse();
        assertThat(enterpriseService.getUsageSummary(10L, "acme").totalRecords()).isEqualTo(1);

        // ON DELETE CASCADE removes all child records when org is deleted
        jdbcTemplate.update("DELETE FROM enterprise_organizations WHERE org_key = 'acme'");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_workspaces", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_memberships", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_policies", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_usage_records", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_audit_events", Integer.class)).isZero();
    }
}
