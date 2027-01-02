package com.orynx.execution.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Shared hardening helpers for container-backed execution runtimes.
 * Never forwards host secrets into containers; only minimal CLI lookup vars
 * are supplied to the host docker binary itself.
 */
final class DockerCliSupport {

    static final int MAX_EMITTED_ARTIFACT_BYTES = 1_048_576; // 1 MiB
    private static final Pattern DIGEST_IMAGE_PATTERN = Pattern.compile("^[a-zA-Z0-9._/:\\-]+@sha256:[0-9a-fA-F]{64}$");
    private static final Pattern SAFE_ARTIFACT_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$");
    private static final List<String> HOST_CLI_LOOKUP_KEYS = List.of(
            "PATH", "Path", "SystemRoot", "USERPROFILE", "HOME", "DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CONTEXT", "TEMP", "TMP"
    );

    private DockerCliSupport() {}

    /**
     * Minimal environment for launching the host docker CLI binary on Linux/macOS/Windows.
     * Container environment remains strictly isolated (no -e forwarding of host vars).
     */
    static Map<String, String> minimalDockerCliEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        for (String key : HOST_CLI_LOOKUP_KEYS) {
            String val = System.getenv(key);
            if (val != null && !val.isEmpty()) {
                env.put(key, val);
            }
        }
        return env;
    }

    /**
     * Rejects client-supplied payload.orgRefId when it conflicts with authoritative context.orgRefId.
     */
    static boolean hasOrgMismatch(RuntimeExecutionRequest request) {
        if (request == null || request.context() == null || request.context().orgRefId() == null) {
            return false;
        }
        Object rawPayloadOrg = request.payload().get("orgRefId");
        if (rawPayloadOrg == null) {
            return false;
        }
        Long payloadOrg = null;
        if (rawPayloadOrg instanceof Number n) {
            payloadOrg = n.longValue();
        } else {
            try {
                payloadOrg = Long.parseLong(rawPayloadOrg.toString().trim());
            } catch (NumberFormatException ignored) {
                return true;
            }
        }
        return !request.context().orgRefId().equals(payloadOrg);
    }

    /**
     * Matches image against exact allowlist entry (repo:tag or digest-pinned repo@sha256:64hex).
     */
    static boolean matchesImageAllowlist(String image, Set<String> allowlist) {
        if (image == null || image.isBlank() || allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        String trimmed = image.trim();
        if (allowlist.contains(trimmed)) {
            return true;
        }
        if (DIGEST_IMAGE_PATTERN.matcher(trimmed).matches()) {
            String repo = trimmed.substring(0, trimmed.indexOf('@'));
            for (String allowed : allowlist) {
                if (allowed.equals(trimmed) || allowed.equals(repo)) {
                    return true;
                }
            }
        }
        return false;
    }

    static Map<String, Object> buildAudit(String runtimeId, RuntimeType runtimeType, RuntimeExecutionRequest req) {
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("runtimeId", runtimeId);
        audit.put("runtimeType", runtimeType.name());
        if (req != null && req.context() != null) {
            if (req.context().userId() != null) audit.put("userId", req.context().userId());
            if (req.context().orgRefId() != null) audit.put("orgRefId", req.context().orgRefId());
            if (req.context().missionId() != null) audit.put("missionId", req.context().missionId());
            if (req.context().workflowId() != null) audit.put("workflowId", req.context().workflowId());
            if (req.context().executionId() != null) audit.put("executionId", req.context().executionId());
            if (req.context().taskKey() != null) audit.put("taskKey", req.context().taskKey());
            if (req.context().correlationId() != null) audit.put("correlationId", req.context().correlationId());
        }
        return audit;
    }

    /**
     * Builds a standardized, bounded, secret-redacted artifact descriptor for downstream ArtifactService persistence.
     */
    static Map<String, Object> buildEmittedArtifact(
            String rawFileName,
            String contentType,
            String textContent,
            RuntimeExecutionContext ctx
    ) {
        String safeName = (rawFileName != null && SAFE_ARTIFACT_NAME.matcher(rawFileName.trim()).matches())
                ? rawFileName.trim()
                : "runtime-output.txt";
        String redacted = RuntimeSecretRedactor.truncateAndRedact(textContent != null ? textContent : "", MAX_EMITTED_ARTIFACT_BYTES);
        byte[] bytes = redacted.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> art = new LinkedHashMap<>();
        art.put("fileName", safeName);
        art.put("contentType", contentType != null && !contentType.isBlank() ? contentType.trim() : "text/plain");
        art.put("contentText", redacted);
        art.put("sizeBytes", bytes.length);
        art.put("sha256", sha256Hex(bytes));
        if (ctx != null) {
            if (ctx.orgRefId() != null) art.put("orgRefId", ctx.orgRefId());
            if (ctx.missionId() != null) art.put("missionId", ctx.missionId());
            if (ctx.taskKey() != null) art.put("taskKey", ctx.taskKey());
        }
        return art;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            return "";
        }
    }
}
