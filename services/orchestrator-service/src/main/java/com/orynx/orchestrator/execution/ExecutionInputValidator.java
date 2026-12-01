package com.orynx.orchestrator.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Validates and serializes untrusted runtime workflow execution input payloads.
 * Enforces strict byte, depth, key/element count, string length, and secret-injection bounds.
 */
public final class ExecutionInputValidator {

    public static final int MAX_INPUT_BYTES = 32_768;
    public static final int MAX_DEPTH = 8;
    public static final int MAX_ELEMENTS = 256;
    public static final int MAX_KEY_LENGTH = 128;
    public static final int MAX_STRING_LENGTH = 8_192;

    private static final Pattern SECRET_SYNTAX_PATTERN = Pattern.compile("\\{\\{\\s*secret\\s*:", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private ExecutionInputValidator() {}

    public static String validateAndSerialize(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        int[] totalElements = new int[]{0};
        validateNode(input, 1, totalElements);
        try {
            String json = OBJECT_MAPPER.writeValueAsString(input);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_INPUT_BYTES) {
                throw new IllegalArgumentException(
                        "Execution input exceeds maximum size of " + MAX_INPUT_BYTES + " bytes (got " + bytes.length + ")"
                );
            }
            return json;
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Execution input could not be serialized as JSON: " + ex.getMessage(), ex);
        }
    }

    public static Map<String, Object> deserializeSafe(String inputJson) {
        if (inputJson == null || inputJson.isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(inputJson, new TypeReference<>() {});
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static void validateNode(Object node, int depth, int[] totalElements) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("Execution input exceeds maximum nesting depth of " + MAX_DEPTH);
        }
        if (node == null || node instanceof Boolean || node instanceof Number) {
            return;
        }
        if (node instanceof String str) {
            if (str.length() > MAX_STRING_LENGTH) {
                throw new IllegalArgumentException("Execution input string value exceeds max length of " + MAX_STRING_LENGTH);
            }
            if (SECRET_SYNTAX_PATTERN.matcher(str).find()) {
                throw new IllegalArgumentException("Execution input must not contain secret reference syntax '{{secret:...}}'");
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (++totalElements[0] > MAX_ELEMENTS) {
                    throw new IllegalArgumentException("Execution input exceeds maximum element count of " + MAX_ELEMENTS);
                }
                if (!(entry.getKey() instanceof String key) || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
                    throw new IllegalArgumentException("Execution input keys must be non-blank strings <= " + MAX_KEY_LENGTH + " chars");
                }
                if (SECRET_SYNTAX_PATTERN.matcher(key).find()) {
                    throw new IllegalArgumentException("Execution input keys must not contain secret reference syntax");
                }
                validateNode(entry.getValue(), depth + 1, totalElements);
            }
            return;
        }
        if (node instanceof Collection<?> list) {
            for (Object item : list) {
                if (++totalElements[0] > MAX_ELEMENTS) {
                    throw new IllegalArgumentException("Execution input exceeds maximum element count of " + MAX_ELEMENTS);
                }
                validateNode(item, depth + 1, totalElements);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                if (++totalElements[0] > MAX_ELEMENTS) {
                    throw new IllegalArgumentException("Execution input exceeds maximum element count of " + MAX_ELEMENTS);
                }
                validateNode(item, depth + 1, totalElements);
            }
            return;
        }
        throw new IllegalArgumentException("Unsupported value type in execution input: " + node.getClass().getSimpleName());
    }
}
