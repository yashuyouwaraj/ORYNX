package com.orynx.auth.security;

import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Step 36: Explicitly controlled, idempotent, fail-safe ADMIN bootstrap runner.
 *
 * <p>Disabled by default ({@code orynx.auth.bootstrap.enabled=false}). Contains zero
 * hardcoded passwords or secrets. When enabled:
 * <ul>
 *   <li>Validates bootstrap email and enforces full {@link PasswordPolicyValidator}</li>
 *   <li>Is idempotent if the configured ADMIN already exists</li>
 *   <li>Refuses to silently elevate an existing non-ADMIN (USER) account</li>
 *   <li>Writes an immutable {@link AuthRoleAudit} record</li>
 * </ul>
 */
@Service
@Slf4j
public class AdminBootstrapService implements ApplicationRunner {

    private static final Pattern BASIC_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final long ADMIN_ROLE_ADVISORY_LOCK_KEY = 360001L;

    private final AuthSecurityProperties properties;
    private final UserRepository userRepository;
    private final AuthRoleAuditRepository roleAuditRepository;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicyValidator passwordPolicyValidator;
    private final AuthSecurityMetrics metrics;
    private final JdbcTemplate jdbcTemplate;

    public AdminBootstrapService(
            AuthSecurityProperties properties,
            UserRepository userRepository,
            AuthRoleAuditRepository roleAuditRepository,
            PasswordEncoder passwordEncoder,
            PasswordPolicyValidator passwordPolicyValidator,
            AuthSecurityMetrics metrics
    ) {
        this(properties, userRepository, roleAuditRepository, passwordEncoder, passwordPolicyValidator, metrics, null);
    }

    @Autowired
    public AdminBootstrapService(
            AuthSecurityProperties properties,
            UserRepository userRepository,
            AuthRoleAuditRepository roleAuditRepository,
            PasswordEncoder passwordEncoder,
            PasswordPolicyValidator passwordPolicyValidator,
            @Autowired(required = false) AuthSecurityMetrics metrics,
            @Autowired(required = false) JdbcTemplate jdbcTemplate
    ) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.roleAuditRepository = roleAuditRepository;
        this.passwordEncoder = passwordEncoder;
        this.passwordPolicyValidator = passwordPolicyValidator;
        this.metrics = metrics;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        runBootstrapIfEnabled();
    }

    @Transactional
    public boolean runBootstrapIfEnabled() {
        AuthSecurityProperties.Bootstrap cfg = properties.getBootstrap();
        if (!cfg.isEnabled()) {
            log.debug("ADMIN bootstrap is disabled (orynx.auth.bootstrap.enabled=false)");
            return false;
        }

        String rawEmail = cfg.getEmail();
        String rawPassword = cfg.getPassword();
        if (rawEmail == null || rawEmail.isBlank() || !BASIC_EMAIL.matcher(rawEmail.trim()).matches()) {
            throw new IllegalStateException(
                    "ADMIN bootstrap enabled but 'orynx.auth.bootstrap.email' is missing or invalid"
            );
        }
        String normalizedEmail = rawEmail.trim().toLowerCase(Locale.ROOT);
        try {
            passwordPolicyValidator.validate(rawPassword, normalizedEmail);
        } catch (AuthSecurityExceptions.PasswordPolicyViolationException ex) {
            throw new IllegalStateException(
                    "ADMIN bootstrap enabled but 'orynx.auth.bootstrap.password' violates password policy: " + ex.getMessage(),
                    ex
            );
        }

        // Serialize concurrent multi-instance startup bootstrap so second replica observes committed ADMIN idempotently
        if (jdbcTemplate != null) {
            jdbcTemplate.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, ADMIN_ROLE_ADVISORY_LOCK_KEY);
        }

        Optional<User> existingOpt = userRepository.findByEmail(normalizedEmail);
        if (existingOpt.isPresent()) {
            User existing = existingOpt.get();
            if ("ADMIN".equalsIgnoreCase(existing.getRole())) {
                log.info("ADMIN bootstrap idempotent no-op: configured ADMIN account already exists (userId={})",
                        existing.getId());
                return false;
            }
            throw new IllegalStateException(
                    "ADMIN bootstrap refused: configured email already exists with non-ADMIN role; "
                            + "silent elevation of existing USER accounts is prohibited"
            );
        }

        User created = userRepository.saveAndFlush(User.builder()
                .email(normalizedEmail)
                .password(passwordEncoder.encode(rawPassword))
                .role("ADMIN")
                .enabled(true)
                .build());

        roleAuditRepository.saveAndFlush(AuthRoleAudit.builder()
                .targetUserId(created.getId())
                .targetEmail(created.getEmail())
                .previousRole(null)
                .newRole("ADMIN")
                .initiatedBy("system:bootstrap")
                .action("BOOTSTRAP_ADMIN")
                .reason("Initial explicitly-enabled ADMIN bootstrap")
                .createdAt(Instant.now())
                .build());

        if (metrics != null) {
            metrics.recordAdminRoleChange("bootstrap_admin");
        }
        log.info("ADMIN bootstrap provisioned initial ADMIN account (userId={})", created.getId());
        return true;
    }
}
