package com.orynx.orchestrator.webhook;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.ExecutionInputValidator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Validates webhook identifiers, HMAC-SHA256 signatures, replay windows, and JSON payloads.
 */
public final class WebhookSecurityValidator {

    public static final int MAX_PAYLOAD_BYTES = ExecutionInputValidator.MAX_INPUT_BYTES;
    public static final int MIN_SECRET_LENGTH = 16;
    public static final int MAX_SECRET_LENGTH = 256;

    private static final Pattern TRIGGER_KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{2,63}$");
    private static final Pattern EVENT_TYPE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,63}$");
    private static final Pattern DELIVERY_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{4,128}$");
    private static final Pattern SIGNATURE_PATTERN = Pattern.compile("^sha256=([0-9a-fA-F]{64})$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private WebhookSecurityValidator() {}

    public static String normalizeAndValidateTriggerKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new WebhookValidationException("triggerKey must not be blank");
        }
        String normalized = rawKey.trim().toLowerCase(Locale.ROOT);
        if (!TRIGGER_KEY_PATTERN.matcher(normalized).matches()) {
            throw new WebhookValidationException("triggerKey must match ^[a-z0-9][a-z0-9_-]{2,63}$");
        }
        return normalized;
    }

    public static String normalizeAndValidateEventType(String rawEventType) {
        if (rawEventType == null || rawEventType.isBlank()) {
            throw new WebhookValidationException("eventType must not be blank");
        }
        String normalized = rawEventType.trim().toLowerCase(Locale.ROOT);
        if (!EVENT_TYPE_PATTERN.matcher(normalized).matches()) {
            throw new WebhookValidationException("eventType must match ^[a-z0-9][a-z0-9._-]{1,63}$");
        }
        return normalized;
    }

    public static String validateDeliveryId(String rawDeliveryId) {
        if (rawDeliveryId == null || rawDeliveryId.isBlank()) {
            throw new WebhookValidationException("X-Webhook-Delivery header is required");
        }
        String trimmed = rawDeliveryId.trim();
        if (!DELIVERY_ID_PATTERN.matcher(trimmed).matches()) {
            throw new WebhookValidationException("X-Webhook-Delivery must match ^[A-Za-z0-9._-]{4,128}$");
        }
        return trimmed;
    }

    public static long parseAndVerifyTimestamp(String rawTimestamp, int replayWindowSeconds, Instant now) {
        if (rawTimestamp == null || rawTimestamp.isBlank()) {
            throw new WebhookUnauthorizedException("X-Webhook-Timestamp header is required");
        }
        long tsSeconds;
        try {
            tsSeconds = Long.parseLong(rawTimestamp.trim());
        } catch (NumberFormatException ex) {
            throw new WebhookUnauthorizedException("Invalid X-Webhook-Timestamp header");
        }
        long nowSeconds = now.getEpochSecond();
        if (Math.abs(nowSeconds - tsSeconds) > replayWindowSeconds) {
            throw new WebhookUnauthorizedException("Webhook timestamp outside allowed replay window");
        }
        return tsSeconds;
    }

    public static void verifyHmacSignature(
            String secret,
            long timestampSeconds,
            byte[] rawBody,
            String signatureHeader
    ) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new WebhookUnauthorizedException("X-Webhook-Signature header is required");
        }
        var matcher = SIGNATURE_PATTERN.matcher(signatureHeader.trim());
        if (!matcher.matches()) {
            throw new WebhookUnauthorizedException("Malformed X-Webhook-Signature header");
        }
        String providedHex = matcher.group(1).toLowerCase(Locale.ROOT);
        String expectedHex = computeHmacSha256Hex(secret, timestampSeconds, rawBody);
        if (!MessageDigest.isEqual(
                providedHex.getBytes(StandardCharsets.UTF_8),
                expectedHex.getBytes(StandardCharsets.UTF_8))) {
            throw new WebhookUnauthorizedException("Invalid webhook signature");
        }
    }

    public static String computeHmacSha256Hex(String secret, long timestampSeconds, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] prefix = (timestampSeconds + ".").getBytes(StandardCharsets.UTF_8);
            mac.update(prefix);
            if (rawBody != null && rawBody.length > 0) {
                mac.update(rawBody);
            }
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    public static Map<String, Object> parseAndValidatePayload(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return Map.of();
        }
        if (rawBody.length > MAX_PAYLOAD_BYTES) {
            throw new WebhookValidationException(
                    "Webhook payload exceeds maximum size of " + MAX_PAYLOAD_BYTES + " bytes"
            );
        }
        Map<String, Object> parsed;
        try {
            parsed = OBJECT_MAPPER.readValue(rawBody, new TypeReference<>() {});
        } catch (Exception ex) {
            throw new WebhookValidationException("Webhook payload must be a valid JSON object");
        }
        if (parsed == null) {
            throw new WebhookValidationException("Webhook payload must be a valid JSON object");
        }
        try {
            ExecutionInputValidator.validateAndSerialize(parsed);
        } catch (IllegalArgumentException ex) {
            throw new WebhookValidationException(ex.getMessage());
        }
        return parsed;
    }

    public static String generateSecretHex() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static String validateProvidedSecret(String rawSecret) {
        if (rawSecret == null || rawSecret.isBlank()) {
            return generateSecretHex();
        }
        String trimmed = rawSecret.trim();
        if (trimmed.length() < MIN_SECRET_LENGTH || trimmed.length() > MAX_SECRET_LENGTH) {
            throw new WebhookValidationException(
                    "Webhook signing secret must be between " + MIN_SECRET_LENGTH + " and " + MAX_SECRET_LENGTH + " characters"
            );
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                throw new WebhookValidationException(
                        "Webhook signing secret must not contain whitespace or control characters"
                );
            }
        }
        return trimmed;
    }
}
