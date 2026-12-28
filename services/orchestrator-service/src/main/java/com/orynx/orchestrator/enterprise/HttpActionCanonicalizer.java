package com.orynx.orchestrator.enterprise;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Single authoritative canonicalizer and SHA-256 action-hash generator for HTTP_CALL governance (WS-3B).
 * Used identically during approval creation, summary display, execution revalidation, and CAS consumption.
 * Never embeds plaintext secret values or encryption keys.
 */
public final class HttpActionCanonicalizer {

    private static final String CANONICAL_VERSION = "orynx-http-action-v1";
    private static final String ABSENT = "<ABSENT>";
    private static final Set<String> SUPPORTED_METHODS = Set.of(
            "GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"
    );

    public record HttpActionInput(
            Long orgId,
            Long userId,
            Long missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String method,
            String url,
            String body,
            Collection<String> secretRefs,
            Long policyVersion
    ) {}

    public record CanonicalHttpAction(
            String method,
            String scheme,
            String normalizedHost,
            int effectivePort,
            String path,
            String query,
            String bodySha256,
            List<String> sortedSecretRefs,
            Long policyVersion,
            String canonicalRepresentation,
            String actionHash
    ) {}

    private HttpActionCanonicalizer() {}

    public static CanonicalHttpAction canonicalize(HttpActionInput input) {
        if (input == null) {
            throw new IllegalArgumentException("HTTP action input is required");
        }
        String method = normalizeMethod(input.method());
        if (input.url() == null || input.url().isBlank()) {
            throw new IllegalArgumentException("HTTP URL is required");
        }
        String rawUrl = input.url().trim();
        rejectAmbiguousUrl(rawUrl);

        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed HTTP URL");
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Only http and https schemes are permitted");
        }
        String normScheme = scheme.toLowerCase(Locale.ROOT);

        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new IllegalArgumentException("URL userInfo credentials are not permitted");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new IllegalArgumentException("URL must include a valid host");
        }
        String normHost = normalizeHost(rawHost);
        int port = resolveEffectivePort(uri, normScheme);

        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        // Preserve exact raw query string (do NOT reorder parameters); distinguish null (absent) vs "" (empty)
        String rawQuery = uri.getRawQuery();
        String queryPart = rawQuery != null ? rawQuery : ABSENT;

        String bodyHash = input.body() != null ? sha256Hex(input.body()) : ABSENT;

        TreeSet<String> sortedRefs = new TreeSet<>();
        if (input.secretRefs() != null) {
            for (String ref : input.secretRefs()) {
                if (ref != null && !ref.isBlank()) {
                    sortedRefs.add(ref.trim());
                }
            }
        }
        List<String> secretList = List.copyOf(sortedRefs);

        String canonical = CANONICAL_VERSION
                + "\norgId=" + valOrAbsent(input.orgId())
                + "\nuserId=" + valOrAbsent(input.userId())
                + "\nmissionId=" + valOrAbsent(input.missionId())
                + "\nworkflowId=" + valOrAbsent(input.workflowId())
                + "\nexecutionId=" + valOrAbsent(input.executionId())
                + "\ntaskKey=" + (input.taskKey() != null ? input.taskKey().trim() : ABSENT)
                + "\nmethod=" + method
                + "\nscheme=" + normScheme
                + "\nhost=" + normHost
                + "\nport=" + port
                + "\npath=" + path
                + "\nquery=" + queryPart
                + "\nbodySha256=" + bodyHash
                + "\nsecretRefs=" + (secretList.isEmpty() ? ABSENT : String.join(",", secretList))
                + "\npolicyVersion=" + valOrAbsent(input.policyVersion());

        String hash = sha256Hex(canonical);
        return new CanonicalHttpAction(
                method, normScheme, normHost, port, path, rawQuery, bodyHash,
                secretList, input.policyVersion(), canonical, hash
        );
    }

    /**
     * Produces a safe, human-readable approval summary without exposing secret values,
     * authorization headers, query strings, or raw request bodies.
     */
    public static String buildSafeSummary(CanonicalHttpAction action, Long workflowId, String taskKey) {
        String secretsLabel = action.sortedSecretRefs().isEmpty()
                ? "none"
                : String.join(",", action.sortedSecretRefs());
        String summary = "Approve outbound HTTP_CALL " + action.method()
                + " " + action.scheme() + "://" + formatHostPort(action.normalizedHost(), action.effectivePort(), action.scheme())
                + " (wf=" + valOrAbsent(workflowId)
                + ", task=" + (taskKey != null ? taskKey : "unknown")
                + ", policyV=" + valOrAbsent(action.policyVersion())
                + ", secrets=" + secretsLabel
                + ", hash=" + action.actionHash().substring(0, 12) + ")";
        return summary.length() > 990 ? summary.substring(0, 990) : summary;
    }

    public static String normalizeHost(String rawHost) {
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isBlank()) {
            throw new IllegalArgumentException("URL host is empty after normalization");
        }
        return h;
    }

    public static String normalizeMethod(String rawMethod) {
        String m = rawMethod == null ? "GET" : rawMethod.trim().toUpperCase(Locale.ROOT);
        if (!SUPPORTED_METHODS.contains(m)) {
            throw new IllegalArgumentException("Unsupported HTTP method: " + m);
        }
        return m;
    }

    public static boolean isMutatingMethod(String method) {
        String m = normalizeMethod(method);
        return "POST".equals(m) || "PUT".equals(m) || "PATCH".equals(m) || "DELETE".equals(m);
    }

    private static void rejectAmbiguousUrl(String rawUrl) {
        for (int i = 0; i < rawUrl.length(); i++) {
            char c = rawUrl.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '\\') {
                throw new IllegalArgumentException("URL contains forbidden control character, whitespace, or backslash");
            }
        }
        String lower = rawUrl.toLowerCase(Locale.ROOT);
        if (lower.contains("%00") || lower.contains("%0d") || lower.contains("%0a")
                || lower.contains("%2e%2e") || lower.contains("%252e")
                || lower.contains("%2f") || lower.contains("%5c")) {
            throw new IllegalArgumentException("URL contains ambiguous or dangerous percent-encoding");
        }
    }

    private static int resolveEffectivePort(URI uri, String normScheme) {
        String rawAuth = uri.getRawAuthority();
        if (rawAuth != null && !rawAuth.isEmpty() && !rawAuth.startsWith("[")) {
            int first = rawAuth.indexOf(':');
            if (first >= 0) {
                if (rawAuth.indexOf(':', first + 1) >= 0) {
                    throw new IllegalArgumentException("Ambiguous port representation in URL");
                }
                String portText = rawAuth.substring(first + 1);
                if (!portText.matches("^[1-9][0-9]{0,4}$")) {
                    throw new IllegalArgumentException("Invalid URL port representation");
                }
            }
        }
        int port = uri.getPort() == -1 ? ("https".equals(normScheme) ? 443 : 80) : uri.getPort();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("URL port out of range");
        }
        return port;
    }

    private static String formatHostPort(String host, int port, String scheme) {
        String h = host.contains(":") ? "[" + host + "]" : host;
        boolean defaultPort = ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        return defaultPort ? h : h + ":" + port;
    }

    private static String valOrAbsent(Long value) {
        return value != null ? String.valueOf(value) : ABSENT;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 hashing unavailable", ex);
        }
    }
}
