package com.orynx.auth.user;

import com.orynx.auth.auth.JwtService;
import com.orynx.auth.kafka.KafkaProducer;
import com.orynx.auth.security.AuthSecurityExceptions;
import com.orynx.auth.security.AuthSecurityMetrics;
import com.orynx.auth.security.LoginAbuseProtectionService;
import com.orynx.auth.security.PasswordPolicyValidator;
import com.orynx.auth.user.dto.LoginRequest;
import com.orynx.auth.user.dto.RegisterRequest;
import com.orynx.auth.user.event.UserRegisteredEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;

@Slf4j
@Service
public class UserService {

    private final UserRepository userRepository;
    private final KafkaProducer kafkaProducer;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final PasswordPolicyValidator passwordPolicyValidator;
    private final LoginAbuseProtectionService abuseProtectionService;
    private final AuthSecurityMetrics metrics;
    private final String dummyPasswordHash;

    public UserService(
            UserRepository userRepository,
            KafkaProducer kafkaProducer,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this(userRepository, kafkaProducer, passwordEncoder, jwtService,
                new PasswordPolicyValidator(), null, null);
    }

    @Autowired
    public UserService(
            UserRepository userRepository,
            KafkaProducer kafkaProducer,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            PasswordPolicyValidator passwordPolicyValidator,
            @Autowired(required = false) LoginAbuseProtectionService abuseProtectionService,
            @Autowired(required = false) AuthSecurityMetrics metrics
    ) {
        this.userRepository = userRepository;
        this.kafkaProducer = kafkaProducer;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.passwordPolicyValidator = passwordPolicyValidator != null ? passwordPolicyValidator : new PasswordPolicyValidator();
        this.abuseProtectionService = abuseProtectionService;
        this.metrics = metrics;
        // Constant-work BCrypt hash used when account does not exist to mitigate timing enumeration
        String encoded = passwordEncoder != null ? passwordEncoder.encode("orynx-constant-work-dummy-password-36") : null;
        this.dummyPasswordHash = encoded != null ? encoded : "$2a$10$7EqJtq98hPqEX7fNZaFWoOHi6A8Q5v8i2p2w6a6l0z0m5a5u5e5u.";
    }

    public User register(RegisterRequest request) {
        String normalizedEmail = normalizeEmail(request.getEmail());
        try {
            passwordPolicyValidator.validate(request.getPassword(), normalizedEmail);
        } catch (AuthSecurityExceptions.PasswordPolicyViolationException ex) {
            if (metrics != null) {
                metrics.recordRegistration("rejected_policy");
            }
            throw ex;
        }

        if (userRepository.findByEmail(normalizedEmail).isPresent()) {
            if (metrics != null) {
                metrics.recordRegistration("duplicate");
            }
            throw new AuthSecurityExceptions.DuplicateEmailException();
        }

        // Public registration ALWAYS assigns ordinary USER role — never accepts caller-supplied roles
        User user = User.builder()
                .email(normalizedEmail)
                .password(passwordEncoder.encode(request.getPassword()))
                .role("USER")
                .enabled(true)
                .build();

        User savedUser;
        try {
            savedUser = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            if (metrics != null) {
                metrics.recordRegistration("duplicate");
            }
            throw new AuthSecurityExceptions.DuplicateEmailException();
        }

        UserRegisteredEvent event = UserRegisteredEvent.builder()
                .userId(savedUser.getId())
                .email(savedUser.getEmail())
                .build();

        kafkaProducer.publishUserRegisteredEvent(event);

        if (metrics != null) {
            metrics.recordRegistration("success");
        }
        log.info("Registered new USER account (userId={})", savedUser.getId());
        return savedUser;
    }

    public String login(LoginRequest request) {
        return login(request, null);
    }

    public String login(LoginRequest request, String clientIp) {
        String normalizedEmail = normalizeEmail(request.getEmail());

        if (abuseProtectionService != null) {
            abuseProtectionService.checkAllowed(normalizedEmail, clientIp);
        }

        Optional<User> userOpt = userRepository.findByEmail(normalizedEmail);
        if (userOpt.isEmpty()) {
            // Execute constant-work BCrypt verification to reduce timing differences vs existing users
            passwordEncoder.matches(request.getPassword(), dummyPasswordHash);
            handleFailedLogin(normalizedEmail, clientIp);
            throw new AuthSecurityExceptions.InvalidCredentialsException();
        }

        User user = userOpt.get();
        boolean passwordMatches = passwordEncoder.matches(request.getPassword(), user.getPassword());

        if (!passwordMatches || !user.isEnabled()) {
            handleFailedLogin(normalizedEmail, clientIp);
            throw new AuthSecurityExceptions.InvalidCredentialsException();
        }

        if (abuseProtectionService != null) {
            abuseProtectionService.recordSuccess(normalizedEmail);
        }
        if (metrics != null) {
            metrics.recordLoginAttempt("success");
        }
        log.info("Authentication succeeded for userId={}", user.getId());

        return jwtService.generateToken(user.getEmail(), user.getId(), user.getRole());
    }

    private void handleFailedLogin(String normalizedEmail, String clientIp) {
        if (abuseProtectionService != null) {
            abuseProtectionService.recordFailure(normalizedEmail, clientIp);
        }
        if (metrics != null) {
            metrics.recordLoginAttempt("failure");
        }
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
