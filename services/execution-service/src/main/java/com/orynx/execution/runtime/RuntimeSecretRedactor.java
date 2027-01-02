package com.orynx.execution.runtime;

import java.util.regex.Pattern;

/**
 * Redacts common secret patterns from runtime stdout, stderr, and error messages.
 */
public final class RuntimeSecretRedactor {

    private static final Pattern BEARER = Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._\\-+/=]{8,}");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)((?:api[_-]?key|password|passwd|secret|token|access[_-]?key|x-service-auth)\\s*[:=]\\s*['\"]?)([^\\s,'\";]{4,})"
    );
    private static final Pattern PEM = Pattern.compile(
            "(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----"
    );

    private RuntimeSecretRedactor() {}

    public static String redact(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String out = PEM.matcher(input).replaceAll("[REDACTED_PRIVATE_KEY]");
        out = JWT.matcher(out).replaceAll("[REDACTED_JWT]");
        out = BEARER.matcher(out).replaceAll("$1[REDACTED]");
        out = KEY_VALUE.matcher(out).replaceAll("$1[REDACTED]");
        return out;
    }

    public static String truncateAndRedact(String input, int maxBytes) {
        String redacted = redact(input);
        if (redacted == null) {
            return "";
        }
        int limit = maxBytes > 0 ? maxBytes : 65_536;
        if (redacted.length() <= limit) {
            return redacted;
        }
        return redacted.substring(0, limit) + "\n...[truncated]";
    }
}
