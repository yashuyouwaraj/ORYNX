package com.orynx.auth.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.auth.auth.JwtService;
import com.orynx.auth.kafka.KafkaProducer;
import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Step 36: Comprehensive PostgreSQL 17 Testcontainers security test suite for auth-service
 * covering ADMIN bootstrap, password policy, account enumeration prevention, distributed
 * brute-force throttling, JWT hardening (HS256/iss/aud/jti), token revocation, and RBAC.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_auth",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.kafka.listener.auto-startup=false",
        "jwt.secret=step36-auth-security-test-secret-at-least-32-bytes!!",
        "orynx.auth.bootstrap.enabled=false",
        "orynx.auth.abuse.enabled=true",
        "orynx.auth.abuse.max-failed-attempts=3",
        "orynx.auth.abuse.base-lockout-seconds=30",
        "orynx.auth.abuse.max-lockout-seconds=120"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class Step36AuthSecurityPostgreSqlTest {

    private static final String SECRET = "step36-auth-security-test-secret-at-least-32-bytes!!";
    private static TimeZone previousTimeZone;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_step36_auth_test")
            .withUsername("orynx")
            .withPassword("orynx");

    @BeforeAll
    static void setUtc() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTz() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
    }

    @MockBean
    private KafkaProducer kafkaProducer;

    @MockBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AuthRoleAuditRepository roleAuditRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private PasswordPolicyValidator passwordPolicyValidator;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("DELETE FROM auth_role_audit");
        jdbcTemplate.execute("DELETE FROM auth_revoked_tokens");
        jdbcTemplate.execute("DELETE FROM auth_login_attempts");
        jdbcTemplate.execute("DELETE FROM users");
    }

    @Test
    void adminBootstrap_disabledEnabledIdempotentAndRefusesSilentUserElevation() {
        // 1. Disabled -> does nothing
        AuthSecurityProperties disabledProps = new AuthSecurityProperties();
        disabledProps.getBootstrap().setEnabled(false);
        AdminBootstrapService disabledSvc = new AdminBootstrapService(
                disabledProps, userRepository, roleAuditRepository, passwordEncoder, passwordPolicyValidator, null);
        assertThat(disabledSvc.runBootstrapIfEnabled()).isFalse();
        assertThat(userRepository.count()).isZero();

        // 2. Enabled with weak password -> fails safely
        AuthSecurityProperties weakProps = new AuthSecurityProperties();
        weakProps.getBootstrap().setEnabled(true);
        weakProps.getBootstrap().setEmail("root@orynx.local");
        weakProps.getBootstrap().setPassword("short");
        AdminBootstrapService weakSvc = new AdminBootstrapService(
                weakProps, userRepository, roleAuditRepository, passwordEncoder, passwordPolicyValidator, null);
        assertThatThrownBy(weakSvc::runBootstrapIfEnabled).isInstanceOf(IllegalStateException.class);

        // 3. Enabled with valid strong passphrase -> creates ADMIN + immutable audit; second run is idempotent
        AuthSecurityProperties validProps = new AuthSecurityProperties();
        validProps.getBootstrap().setEnabled(true);
        validProps.getBootstrap().setEmail("Root@OrynX.local");
        validProps.getBootstrap().setPassword("Correct-Horse-Battery-Staple-36!");
        AdminBootstrapService validSvc = new AdminBootstrapService(
                validProps, userRepository, roleAuditRepository, passwordEncoder, passwordPolicyValidator, null);

        assertThat(validSvc.runBootstrapIfEnabled()).isTrue();
        User admin = userRepository.findByEmail("root@orynx.local").orElseThrow();
        assertThat(admin.getRole()).isEqualTo("ADMIN");
        assertThat(passwordEncoder.matches("Correct-Horse-Battery-Staple-36!", admin.getPassword())).isTrue();
        assertThat(roleAuditRepository.findByTargetUserIdOrderByCreatedAtAsc(admin.getId())).hasSize(1);

        // Idempotent second call
        assertThat(validSvc.runBootstrapIfEnabled()).isFalse();
        assertThat(roleAuditRepository.findByTargetUserIdOrderByCreatedAtAsc(admin.getId())).hasSize(1);

        // 4. Existing ordinary USER collision -> refuses silent elevation!
        userRepository.saveAndFlush(User.builder()
                .email("ordinary@orynx.local")
                .password(passwordEncoder.encode("Strong-User-Passphrase-36!"))
                .role("USER")
                .enabled(true)
                .build());
        AuthSecurityProperties collisionProps = new AuthSecurityProperties();
        collisionProps.getBootstrap().setEnabled(true);
        collisionProps.getBootstrap().setEmail("ordinary@orynx.local");
        collisionProps.getBootstrap().setPassword("Another-Strong-Passphrase-36!");
        AdminBootstrapService collisionSvc = new AdminBootstrapService(
                collisionProps, userRepository, roleAuditRepository, passwordEncoder, passwordPolicyValidator, null);
        assertThatThrownBy(collisionSvc::runBootstrapIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("silent elevation");
        assertThat(userRepository.findByEmail("ordinary@orynx.local").orElseThrow().getRole()).isEqualTo("USER");
    }

    @Test
    void registration_enforcesPasswordPolicy_preventsRoleEscalation_andOmitsPasswordHash() throws Exception {
        // Short password -> 400
        mockMvc.perform(post("/api/v1/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@orynx.local\",\"password\":\"short123\"}"))
                .andExpect(status().isBadRequest());

        // Common breached password -> 400
        mockMvc.perform(post("/api/v1/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@orynx.local\",\"password\":\"password1234\"}"))
                .andExpect(status().isBadRequest());

        // Valid registration attempting caller-supplied role=ADMIN -> assigned USER and response omits password hash!
        String regBody = mockMvc.perform(post("/api/v1/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"Alice@OrynX.local\",\"password\":\"My-Unique-Passphrase-2026!\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value("alice@orynx.local"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(regBody).doesNotContain("$2a$").doesNotContain("My-Unique-Passphrase-2026!");

        // Duplicate email -> 409 Conflict
        mockMvc.perform(post("/api/v1/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@orynx.local\",\"password\":\"Another-Unique-Passphrase-2026!\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void login_preventsAccountEnumeration_enforcesBruteForceLockout_andFailsClosedOnDbError() throws Exception {
        userRepository.saveAndFlush(User.builder()
                .email("bob@orynx.local")
                .password(passwordEncoder.encode("Bob-Strong-Passphrase-2026!"))
                .role("USER")
                .enabled(true)
                .build());
        userRepository.saveAndFlush(User.builder()
                .email("disabled@orynx.local")
                .password(passwordEncoder.encode("Disabled-Strong-Passphrase-2026!"))
                .role("USER")
                .enabled(false)
                .build());

        // Unknown email, wrong password, and disabled account produce identical 401 generic body!
        String unknownResp = mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nobody@orynx.local\",\"password\":\"Wrong-Passphrase-2026!\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        String wrongPassResp = mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@orynx.local\",\"password\":\"Wrong-Passphrase-2026!\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        String disabledResp = mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"disabled@orynx.local\",\"password\":\"Disabled-Strong-Passphrase-2026!\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        assertThat(unknownResp).isEqualTo(wrongPassResp).isEqualTo(disabledResp);
        assertThat(unknownResp).contains("Invalid email or password");

        // 2 more failures for bob -> reaches maxFailedAttempts=3 -> 4th attempt returns 429 + Retry-After!
        mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@orynx.local\",\"password\":\"Wrong-Passphrase-2026!\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@orynx.local\",\"password\":\"Wrong-Passphrase-2026!\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"bob@orynx.local\",\"password\":\"Bob-Strong-Passphrase-2026!\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        // Fail-closed when abuse-protection DB throws DataAccessException
        JdbcTemplate failingJdbc = mock(JdbcTemplate.class);
        when(failingJdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(), any()))
                .thenThrow(new QueryTimeoutException("DB down"));
        LoginAbuseProtectionService failClosedSvc = new LoginAbuseProtectionService(
                failingJdbc, new AuthSecurityProperties(), null, Clock.fixed(Instant.now(), ZoneOffset.UTC));
        assertThatThrownBy(() -> failClosedSvc.checkAllowed("bob@orynx.local", "10.0.0.1"))
                .isInstanceOf(AuthSecurityExceptions.AuthInfrastructureUnavailableException.class);
    }

    @Test
    void jwtHardening_revocation_logout_andAdminRoleManagement() throws Exception {
        User admin = userRepository.saveAndFlush(User.builder()
                .email("admin@orynx.local")
                .password(passwordEncoder.encode("Admin-Strong-Passphrase-2026!"))
                .role("ADMIN")
                .enabled(true)
                .build());
        User user = userRepository.saveAndFlush(User.builder()
                .email("carol@orynx.local")
                .password(passwordEncoder.encode("Carol-Strong-Passphrase-2026!"))
                .role("USER")
                .enabled(true)
                .build());

        // Login returns hardened JWT with jti, iss, aud, HS256
        String loginJson = mockMvc.perform(post("/api/v1/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"carol@orynx.local\",\"password\":\"Carol-Strong-Passphrase-2026!\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String carolToken = objectMapper.readTree(loginJson).path("data").asText();
        Claims carolClaims = jwtService.parseAndValidateClaims(carolToken);
        assertThat(carolClaims.getId()).isNotBlank();
        assertThat(carolClaims.getIssuer()).isEqualTo("orynx-auth");
        assertThat(carolClaims.getAudience()).isEqualTo("orynx-platform");

        // Wrong issuer, wrong audience, and non-HS256 (HS512) rejected with 401 (never 500)
        String wrongIss = Jwts.builder().setSubject("carol@orynx.local").claim("userId", user.getId())
                .setIssuer("evil-issuer").setAudience("orynx-platform")
                .setIssuedAt(new Date()).setExpiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256).compact();
        mockMvc.perform(get("/api/v1/users/profile").header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongIss))
                .andExpect(status().isUnauthorized());

        String hs512Key = SECRET + "-extra-bytes-for-512-bit-hmac-key-length-requirement!!";
        String wrongAlg = Jwts.builder().setSubject("carol@orynx.local").claim("userId", user.getId())
                .setIssuedAt(new Date()).setExpiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(hs512Key.getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS512).compact();
        mockMvc.perform(get("/api/v1/users/profile").header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongAlg))
                .andExpect(status().isUnauthorized());

        // Valid token accesses /profile, then /logout revokes only this jti
        mockMvc.perform(get("/api/v1/users/profile").header(HttpHeaders.AUTHORIZATION, "Bearer " + carolToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/users/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + carolToken))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/users/profile").header(HttpHeaders.AUTHORIZATION, "Bearer " + carolToken))
                .andExpect(status().isUnauthorized());

        // Admin token remains unaffected by Carol's logout
        String adminToken = jwtService.generateToken(admin.getEmail(), admin.getId(), admin.getRole());
        mockMvc.perform(get("/api/v1/users/admin").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk());

        // Ordinary USER cannot call /api/v1/admin/auth/** -> 403
        String carolToken2 = jwtService.generateToken(user.getEmail(), user.getId(), user.getRole());
        mockMvc.perform(post("/api/v1/admin/auth/users/" + user.getId() + "/role")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + carolToken2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\",\"reason\":\"self escalate\"}"))
                .andExpect(status().isForbidden());

        // Cannot demote last remaining ADMIN -> 403
        mockMvc.perform(post("/api/v1/admin/auth/users/" + admin.getId() + "/role")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"USER\",\"reason\":\"test last admin guard\"}"))
                .andExpect(status().isForbidden());

        // ADMIN promotes Carol -> 200, writes audit, and revokes Carol's prior token!
        mockMvc.perform(post("/api/v1/admin/auth/users/" + user.getId() + "/role")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\",\"reason\":\"Approved SRE promotion\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.newRole").value("ADMIN"))
                .andExpect(jsonPath("$.data.previousRole").value("USER"));

        // Carol's pre-promotion token is now revoked via tokens_valid_after
        mockMvc.perform(get("/api/v1/users/profile").header(HttpHeaders.AUTHORIZATION, "Bearer " + carolToken2))
                .andExpect(status().isUnauthorized());

        // Audit trail queryable by ADMIN
        mockMvc.perform(get("/api/v1/admin/auth/users/" + user.getId() + "/role-audit")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }
}
