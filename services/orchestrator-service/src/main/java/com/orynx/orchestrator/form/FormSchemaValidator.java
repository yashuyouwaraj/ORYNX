package com.orynx.orchestrator.form;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.form.dto.FormFieldDefinition;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class FormSchemaValidator {

    public static final int MAX_PAYLOAD_BYTES = 65_536;
    public static final int MAX_FIELDS = 50;
    public static final int MAX_SUBMISSION_KEY_LENGTH = 96;
    public static final int MAX_TEXT_LENGTH = 4_000;

    private static final Pattern FORM_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{2,63}$");
    private static final Pattern FIELD_NAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_.-]{0,63}$");
    private static final Pattern SUBMISSION_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._:/-]{1,96}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Set<String> SUPPORTED_TYPES = Set.of("text", "number", "boolean", "email", "select");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private FormSchemaValidator() {
    }

    public static String normalizeAndValidateFormKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new FormValidationException("formKey must not be blank");
        }
        String normalized = rawKey.trim().toLowerCase(Locale.ROOT);
        if (!FORM_KEY_PATTERN.matcher(normalized).matches()) {
            throw new FormValidationException(
                    "formKey must be 3-64 characters of lowercase alphanumeric, '-' or '_', starting with alphanumeric"
            );
        }
        return normalized;
    }

    public static String validateSubmissionKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new FormValidationException("Idempotency-Key header is required for form submissions");
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_SUBMISSION_KEY_LENGTH) {
            throw new FormValidationException(
                    "Idempotency-Key header must not exceed " + MAX_SUBMISSION_KEY_LENGTH + " characters"
            );
        }
        if (!SUBMISSION_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new FormValidationException("Idempotency-Key header contains invalid characters");
        }
        return trimmed;
    }

    public static String validateAndSerializeFields(List<FormFieldDefinition> rawFields) {
        if (rawFields == null || rawFields.isEmpty()) {
            throw new FormValidationException("fields must contain at least one field definition");
        }
        if (rawFields.size() > MAX_FIELDS) {
            throw new FormValidationException("fields must not exceed " + MAX_FIELDS + " definitions");
        }

        List<FormFieldDefinition> normalized = new ArrayList<>(rawFields.size());
        Set<String> seenNames = new HashSet<>();
        for (FormFieldDefinition field : rawFields) {
            if (field == null) {
                throw new FormValidationException("field definition must not be null");
            }
            String name = field.getName() != null ? field.getName().trim() : "";
            if (!FIELD_NAME_PATTERN.matcher(name).matches()) {
                throw new FormValidationException("Invalid field name: '" + name + "'");
            }
            if (!seenNames.add(name)) {
                throw new FormValidationException("Duplicate field name: '" + name + "'");
            }

            String label = field.getLabel() != null ? field.getLabel().trim() : "";
            if (label.isEmpty() || label.length() > 120) {
                throw new FormValidationException("Field '" + name + "' label must be 1-120 characters");
            }

            String type = field.getType() != null ? field.getType().trim().toLowerCase(Locale.ROOT) : "";
            if (!SUPPORTED_TYPES.contains(type)) {
                throw new FormValidationException("Unsupported field type '" + type + "' for field '" + name + "'");
            }

            List<String> options = null;
            if ("select".equals(type)) {
                List<String> rawOptions = field.getOptions();
                if (rawOptions == null || rawOptions.isEmpty() || rawOptions.size() > 50) {
                    throw new FormValidationException("Select field '" + name + "' must declare 1-50 options");
                }
                options = new ArrayList<>(rawOptions.size());
                for (String opt : rawOptions) {
                    String trimmedOpt = opt != null ? opt.trim() : "";
                    if (trimmedOpt.isEmpty() || trimmedOpt.length() > 120) {
                        throw new FormValidationException("Select option for '" + name + "' must be 1-120 characters");
                    }
                    options.add(trimmedOpt);
                }
            }

            normalized.add(FormFieldDefinition.builder()
                    .name(name)
                    .label(label)
                    .type(type)
                    .required(field.isRequired())
                    .options(options)
                    .build());
        }

        try {
            return OBJECT_MAPPER.writeValueAsString(normalized);
        } catch (Exception ex) {
            throw new FormValidationException("Unable to serialize form fields");
        }
    }

    public static List<FormFieldDefinition> deserializeFields(String fieldsJson) {
        if (fieldsJson == null || fieldsJson.isBlank()) {
            return List.of();
        }
        try {
            return OBJECT_MAPPER.readValue(fieldsJson, new TypeReference<List<FormFieldDefinition>>() {});
        } catch (Exception ex) {
            throw new FormValidationException("Invalid stored form field schema");
        }
    }

    public static Map<String, Object> parseAndValidateSubmissionPayload(
            byte[] rawBody,
            List<FormFieldDefinition> fields
    ) {
        if (rawBody != null && rawBody.length > MAX_PAYLOAD_BYTES) {
            throw new FormValidationException(
                    "Form submission payload exceeds maximum size of " + MAX_PAYLOAD_BYTES + " bytes"
            );
        }
        if (rawBody == null || rawBody.length == 0) {
            throw new FormValidationException("Form submission JSON body is required");
        }
        String text = new String(rawBody, StandardCharsets.UTF_8).trim();
        if (text.isEmpty() || !text.startsWith("{")) {
            throw new FormValidationException("Form submission payload must be a JSON object");
        }

        Map<String, Object> rawMap;
        try {
            rawMap = OBJECT_MAPPER.readValue(text, new TypeReference<Map<String, Object>>() {});
        } catch (Exception ex) {
            throw new FormValidationException("Form submission payload is not valid JSON");
        }
        if (rawMap == null) {
            throw new FormValidationException("Form submission payload must be a JSON object");
        }

        Map<String, FormFieldDefinition> fieldByName = new HashMap<>();
        for (FormFieldDefinition def : fields) {
            fieldByName.put(def.getName(), def);
        }
        for (String submittedKey : rawMap.keySet()) {
            if (!fieldByName.containsKey(submittedKey)) {
                throw new FormValidationException("Unknown form field: '" + submittedKey + "'");
            }
        }

        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (FormFieldDefinition def : fields) {
            Object rawVal = rawMap.get(def.getName());
            if (rawVal == null) {
                if (def.isRequired()) {
                    throw new FormValidationException(def.getName(), "Missing required field: '" + def.getName() + "'");
                }
                continue;
            }
            Object validated = validateFieldValue(def, rawVal);
            if (validated != null) {
                sanitized.put(def.getName(), validated);
            }
        }
        return sanitized;
    }

    private static Object validateFieldValue(FormFieldDefinition def, Object rawVal) {
        String name = def.getName();
        return switch (def.getType()) {
            case "text" -> {
                if (!(rawVal instanceof String s)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a string");
                }
                String trimmed = s.trim();
                if (trimmed.isEmpty()) {
                    if (def.isRequired()) {
                        throw new FormValidationException(name, "Missing required field: '" + name + "'");
                    }
                    yield null;
                }
                if (trimmed.length() > MAX_TEXT_LENGTH) {
                    throw new FormValidationException(name, "Field '" + name + "' exceeds " + MAX_TEXT_LENGTH + " characters");
                }
                yield trimmed;
            }
            case "email" -> {
                if (!(rawVal instanceof String s)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be an email string");
                }
                String trimmed = s.trim();
                if (trimmed.isEmpty()) {
                    if (def.isRequired()) {
                        throw new FormValidationException(name, "Missing required field: '" + name + "'");
                    }
                    yield null;
                }
                if (trimmed.length() > 254 || !EMAIL_PATTERN.matcher(trimmed).matches()) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a valid email address");
                }
                yield trimmed;
            }
            case "number" -> {
                if (!(rawVal instanceof Number n)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a number");
                }
                double d = n.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a finite number");
                }
                yield n;
            }
            case "boolean" -> {
                if (!(rawVal instanceof Boolean b)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a boolean");
                }
                yield b;
            }
            case "select" -> {
                if (!(rawVal instanceof String s)) {
                    throw new FormValidationException(name, "Field '" + name + "' must be a string option");
                }
                String trimmed = s.trim();
                if (trimmed.isEmpty()) {
                    if (def.isRequired()) {
                        throw new FormValidationException(name, "Missing required field: '" + name + "'");
                    }
                    yield null;
                }
                if (def.getOptions() == null || !def.getOptions().contains(trimmed)) {
                    throw new FormValidationException(name, "Field '" + name + "' value is not an allowed option");
                }
                yield trimmed;
            }
            default -> throw new FormValidationException(name, "Unsupported field type: '" + def.getType() + "'");
        };
    }
}
