package com.orynx.auth.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Step 36: Modern, NIST-aligned password policy validator applied consistently across
 * public registration and ADMIN bootstrap paths.
 *
 * <p>Never logs or echoes the candidate password. Enforces UTF-8 byte upper bound (72 bytes)
 * to prevent BCrypt silent truncation and DoS.
 */
@Component
public class PasswordPolicyValidator {

    private static final Set<String> COMMON_COMPROMISED_PASSWORDS = Set.of(
            "password1234",
            "password12345",
            "123456789012",
            "1234567890123",
            "qwerty123456",
            "qwertyuiop12",
            "admin1234567",
            "administrator",
            "letmein12345",
            "welcome12345",
            "changeme1234",
            "orynxpassword",
            "orynxadmin123",
            "aaaaaaaaaaaa",
            "000000000000"
    );

    private final AuthSecurityProperties properties;

    public PasswordPolicyValidator() {
        this(new AuthSecurityProperties());
    }

    @Autowired
    public PasswordPolicyValidator(AuthSecurityProperties properties) {
        this.properties = properties != null ? properties : new AuthSecurityProperties();
    }

    public void validate(String rawPassword, String email) {
        int minLen = Math.max(8, properties.getPassword().getMinLength());
        int maxBytes = Math.min(72, Math.max(minLen, properties.getPassword().getMaxBytes()));

        if (rawPassword == null || rawPassword.isBlank()) {
            throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                    "Password must not be blank"
            );
        }
        if (rawPassword.length() < minLen) {
            throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                    "Password must be at least " + minLen + " characters long"
            );
        }
        if (rawPassword.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                    "Password must not exceed " + maxBytes + " bytes"
            );
        }
        for (int i = 0; i < rawPassword.length(); i++) {
            char c = rawPassword.charAt(i);
            if (Character.isISOControl(c)) {
                throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                        "Password must not contain control characters"
                );
            }
        }
        String lower = rawPassword.trim().toLowerCase(Locale.ROOT);
        if (COMMON_COMPROMISED_PASSWORDS.contains(lower)) {
            throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                    "Password is too common; choose a stronger passphrase"
            );
        }
        if (email != null && !email.isBlank()) {
            String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
            if (lower.equals(normalizedEmail)) {
                throw new AuthSecurityExceptions.PasswordPolicyViolationException(
                        "Password must not match the account email"
                );
            }
        }
    }
}
