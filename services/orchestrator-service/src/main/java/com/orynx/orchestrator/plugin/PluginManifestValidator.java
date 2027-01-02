package com.orynx.orchestrator.plugin;

import com.orynx.orchestrator.artifact.MinioObjectStorageClient;
import com.orynx.orchestrator.capability.CapabilityValidationException;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Strict validator for plugin manifests, permissions, trust tiers, and SHA-256 integrity.
 */
public final class PluginManifestValidator {

    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,62}$");
    private static final Pattern SEMVER_PATTERN = Pattern.compile("^[0-9]+\\.[0-9]+\\.[0-9]+(-[a-zA-Z0-9.-]+)?$");

    public static final Set<String> ALLOWED_VISIBILITY = Set.of("PUBLIC", "ORG_PRIVATE");
    public static final Set<String> ALLOWED_TRUST_TIERS = Set.of("VERIFIED", "ORG_PRIVATE", "UNTRUSTED");
    public static final Set<String> ALLOWED_RUNTIME_TYPES = Set.of("PYTHON", "BROWSER", "DOCKER", "TERMINAL");

    public static final Set<String> FORBIDDEN_PERMISSIONS = Set.of(
            "backend.direct", "secrets.read_all", "host.shell", "docker.socket",
            "host.filesystem", "db.direct", "jwt.signing", "admin.override"
    );

    public static final Set<String> ALLOWED_PERMISSIONS = Set.of(
            "artifact.read", "artifact.write", "memory.read", "memory.write",
            "capability.invoke", "runtime.python", "runtime.browser", "runtime.docker",
            "runtime.terminal", "network.egress.allowlisted", "webhook.emit", "notification.send"
    );

    public static final Set<String> SENSITIVE_PERMISSIONS = Set.of(
            "runtime.browser", "runtime.docker", "runtime.terminal", "network.egress.allowlisted"
    );

    private PluginManifestValidator() {}

    public static String validateKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new CapabilityValidationException("pluginKey is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!KEY_PATTERN.matcher(normalized).matches()) {
            throw new CapabilityValidationException("Invalid pluginKey format: " + raw);
        }
        return normalized;
    }

    public static String validateVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new CapabilityValidationException("version is required");
        }
        String trimmed = raw.trim();
        if (!SEMVER_PATTERN.matcher(trimmed).matches()) {
            throw new CapabilityValidationException("version must follow semver (e.g. 1.0.0)");
        }
        return trimmed;
    }

    public static List<String> validatePermissions(List<String> raw, String trustTier) {
        if (raw == null) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (String p : raw) {
            if (p == null || p.isBlank()) continue;
            String token = p.trim().toLowerCase(Locale.ROOT);
            if (FORBIDDEN_PERMISSIONS.contains(token)) {
                throw new CapabilityValidationException("Forbidden plugin permission: " + token);
            }
            if (!ALLOWED_PERMISSIONS.contains(token)) {
                throw new CapabilityValidationException("Unknown or disallowed plugin permission: " + token);
            }
            if ("UNTRUSTED".equals(trustTier) && SENSITIVE_PERMISSIONS.contains(token)) {
                throw new CapabilityValidationException(
                        "UNTRUSTED plugins cannot request sensitive permission: " + token
                );
            }
            if (!normalized.contains(token)) {
                normalized.add(token);
            }
        }
        return normalized;
    }

    public static String validateRuntimeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_RUNTIME_TYPES.contains(norm)) {
            throw new CapabilityValidationException("Unsupported requiredRuntimeType: " + norm);
        }
        return norm;
    }

    public static String sha256(String manifestJson) {
        return MinioObjectStorageClient.sha256Hex(
                (manifestJson != null ? manifestJson : "").getBytes(StandardCharsets.UTF_8)
        );
    }
}
