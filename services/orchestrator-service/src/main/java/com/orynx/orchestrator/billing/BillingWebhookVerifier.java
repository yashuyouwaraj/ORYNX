package com.orynx.orchestrator.billing;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Constant-time HMAC-SHA256 webhook signature and replay-window verifier for Stripe & Razorpay.
 */
public final class BillingWebhookVerifier {

    public static final long MAX_TIMESTAMP_SKEW_SECONDS = 300L;

    private BillingWebhookVerifier() {}

    public static boolean verifyStripeSignature(String rawBody, String stripeSigHeader, String secret, long nowEpochSeconds) {
        if (isBlank(rawBody) || isBlank(stripeSigHeader) || isBlank(secret)) {
            return false;
        }
        String timestamp = null;
        String v1 = null;
        for (String part : stripeSigHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if ("t".equals(kv[0])) timestamp = kv[1].trim();
            if ("v1".equals(kv[0])) v1 = kv[1].trim();
        }
        if (isBlank(timestamp) || isBlank(v1)) {
            return false;
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp);
        } catch (NumberFormatException ex) {
            return false;
        }
        if (Math.abs(nowEpochSeconds - ts) > MAX_TIMESTAMP_SKEW_SECONDS) {
            return false;
        }
        String expected = hmacSha256Hex(secret, timestamp + "." + rawBody);
        return constantTimeEquals(expected, v1);
    }

    public static boolean verifyRazorpaySignature(String rawBody, String signatureHeader, String secret) {
        if (isBlank(rawBody) || isBlank(signatureHeader) || isBlank(secret)) {
            return false;
        }
        String expected = hmacSha256Hex(secret, rawBody);
        return constantTimeEquals(expected, signatureHeader.trim());
    }

    public static String hmacSha256Hex(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public static long nowEpochSeconds() {
        return Instant.now().getEpochSecond();
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.toLowerCase().getBytes(StandardCharsets.UTF_8),
                b.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
