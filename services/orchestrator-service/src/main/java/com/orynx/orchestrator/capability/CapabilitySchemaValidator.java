package com.orynx.orchestrator.capability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Validates capability identifiers, semantic versions, and bounded JSON schema/metadata payloads.
 */
public final class CapabilitySchemaValidator {

    public static final int MAX_SCHEMA_BYTES = 32_768;
    public static final int MAX_METADATA_BYTES = 16_384;
    public static final int MAX_DEPTH = 8;
    public static final int MAX_ELEMENTS = 256;
    public static final int MAX_KEY_LENGTH = 128;
    public static final int MAX_STRING_LENGTH = 8_192;

    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{2,63}$");
    private static final Pattern SEMVER_PATTERN = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)$");
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[A-Z0-9_]{2,40}$");
    private static final Pattern SECRET_SYNTAX_PATTERN = Pattern.compile("\\{\\{\\s*secret\\s*:", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private CapabilitySchemaValidator() {}

    public static String normalizeAndValidateKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new CapabilityValidationException("capabilityKey must not be blank");
        }
        String normalized = rawKey.trim().toLowerCase(Locale.ROOT);
        if (!KEY_PATTERN.matcher(normalized).matches()) {
            throw new CapabilityValidationException(
                    "capabilityKey must match ^[a-z0-9][a-z0-9._-]{2,63}$"
            );
        }
        return normalized;
    }

    public static String normalizeAndValidateVersion(String rawVersion) {
        if (rawVersion == null || rawVersion.isBlank()) {
            throw new CapabilityValidationException("version must not be blank");
        }
        String normalized = rawVersion.trim();
        var matcher = SEMVER_PATTERN.matcher(normalized);
        if (!matcher.matches()) {
            throw new CapabilityValidationException("version must follow semantic versioning (MAJOR.MINOR.PATCH)");
        }
        try {
            Integer.parseInt(matcher.group(1));
            Integer.parseInt(matcher.group(2));
            Integer.parseInt(matcher.group(3));
        } catch (NumberFormatException ex) {
            throw new CapabilityValidationException("version components exceed integer bounds");
        }
        return normalized;
    }

    public static String normalizeAndValidateToken(String rawValue, String fieldName) {
        if (rawValue == null || rawValue.isBlank()) {
            throw new CapabilityValidationException(fieldName + " must not be blank");
        }
        String normalized = rawValue.trim().toUpperCase(Locale.ROOT);
        if (!IDENTIFIER_PATTERN.matcher(normalized).matches()) {
            throw new CapabilityValidationException(fieldName + " must match ^[A-Z0-9_]{2,40}$");
        }
        return normalized;
    }

    public static String validateJsonObject(String rawJson, String fieldName, int maxBytes) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        byte[] rawBytes = rawJson.getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length > maxBytes) {
            throw new CapabilityValidationException(
                    fieldName + " exceeds maximum size of " + maxBytes + " bytes"
            );
        }
        Map<String, Object> parsed;
        try {
            parsed = OBJECT_MAPPER.readValue(rawJson, new TypeReference<>() {});
        } catch (JsonProcessingException ex) {
            throw new CapabilityValidationException(fieldName + " must be a valid JSON object");
        }
        if (parsed == null) {
            throw new CapabilityValidationException(fieldName + " must be a valid JSON object");
        }
        int[] totalElements = new int[]{0};
        validateNode(parsed, 1, totalElements, fieldName);
        try {
            return OBJECT_MAPPER.writeValueAsString(parsed);
        } catch (JsonProcessingException ex) {
            throw new CapabilityValidationException(fieldName + " could not be serialized as JSON");
        }
    }

    public static int compareSemver(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int cmp = Integer.compare(Integer.parseInt(pa[i]), Integer.parseInt(pb[i]));
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static void validateNode(Object node, int depth, int[] totalElements, String fieldName) {
        if (depth > MAX_DEPTH) {
            throw new CapabilityValidationException(fieldName + " exceeds maximum nesting depth of " + MAX_DEPTH);
        }
        if (node == null || node instanceof Boolean || node instanceof Number) {
            return;
        }
        if (node instanceof String str) {
            if (str.length() > MAX_STRING_LENGTH) {
                throw new CapabilityValidationException(fieldName + " string value exceeds max length of " + MAX_STRING_LENGTH);
            }
            if (SECRET_SYNTAX_PATTERN.matcher(str).find()) {
                throw new CapabilityValidationException(fieldName + " must not contain secret reference syntax '{{secret:...}}'");
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (++totalElements[0] > MAX_ELEMENTS) {
                    throw new CapabilityValidationException(fieldName + " exceeds maximum element count of " + MAX_ELEMENTS);
                }
                if (!(entry.getKey() instanceof String key) || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
                    throw new CapabilityValidationException(fieldName + " keys must be non-blank strings <= " + MAX_KEY_LENGTH + " chars");
                }
                if (SECRET_SYNTAX_PATTERN.matcher(key).find()) {
                    throw new CapabilityValidationException(fieldName + " keys must not contain secret reference syntax");
                }
                validateNode(entry.getValue(), depth + 1, totalElements, fieldName);
            }
            return;
        }
        if (node instanceof Collection<?> list) {
            for (Object item : list) {
                if (++totalElements[0] > MAX_ELEMENTS) {
                    throw new CapabilityValidationException(fieldName + " exceeds maximum element count of " + MAX_ELEMENTS);
                }
                validateNode(item, depth + 1, totalElements, fieldName);
            }
            return;
        }
        throw new CapabilityValidationException(fieldName + " contains unsupported JSON value type");
    }
}
