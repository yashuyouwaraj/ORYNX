package com.orynx.orchestrator.webhook;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSecurityValidatorTest {

    @Test
    void validatesKeysEventsAndDeliveryIds() {
        assertThat(WebhookSecurityValidator.normalizeAndValidateTriggerKey(" GitHub-Push_1 "))
                .isEqualTo("github-push_1");
        assertThat(WebhookSecurityValidator.normalizeAndValidateEventType(" GitHub.Push "))
                .isEqualTo("github.push");
        assertThat(WebhookSecurityValidator.validateDeliveryId("deliv-1234_abc"))
                .isEqualTo("deliv-1234_abc");

        assertThatThrownBy(() -> WebhookSecurityValidator.normalizeAndValidateTriggerKey("ab"))
                .isInstanceOf(WebhookValidationException.class);
        assertThatThrownBy(() -> WebhookSecurityValidator.validateDeliveryId("bad id!"))
                .isInstanceOf(WebhookValidationException.class);
    }

    @Test
    void enforcesReplayWindowAndHmacSignature() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        long validTs = 1_699_999_900L;
        assertThat(WebhookSecurityValidator.parseAndVerifyTimestamp(String.valueOf(validTs), 300, now))
                .isEqualTo(validTs);

        assertThatThrownBy(() -> WebhookSecurityValidator.parseAndVerifyTimestamp("1699999000", 300, now))
                .isInstanceOf(WebhookUnauthorizedException.class)
                .hasMessageContaining("replay window");

        assertThatThrownBy(() -> WebhookSecurityValidator.parseAndVerifyTimestamp("1700001000", 300, now))
                .isInstanceOf(WebhookUnauthorizedException.class)
                .hasMessageContaining("replay window");

        String secret = "super-secret-signing-key-1234";
        byte[] body = "{\"event\":\"push\"}".getBytes(StandardCharsets.UTF_8);
        String sig = "sha256=" + WebhookSecurityValidator.computeHmacSha256Hex(secret, validTs, body);

        WebhookSecurityValidator.verifyHmacSignature(secret, validTs, body, sig);

        assertThatThrownBy(() -> WebhookSecurityValidator.verifyHmacSignature(
                secret, validTs, "{\"event\":\"tampered\"}".getBytes(StandardCharsets.UTF_8), sig))
                .isInstanceOf(WebhookUnauthorizedException.class);

        assertThatThrownBy(() -> WebhookSecurityValidator.verifyHmacSignature(secret, validTs, body, "bad-sig"))
                .isInstanceOf(WebhookUnauthorizedException.class);
    }

    @Test
    void rejectsMalformedOrSecretInjectedPayload() {
        Map<String, Object> parsed = WebhookSecurityValidator.parseAndValidatePayload(
                "{\"repo\":\"orynx\",\"count\":3}".getBytes(StandardCharsets.UTF_8));
        assertThat(parsed).containsEntry("repo", "orynx").containsEntry("count", 3);

        assertThatThrownBy(() -> WebhookSecurityValidator.parseAndValidatePayload(
                "[1,2,3]".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(WebhookValidationException.class);

        assertThatThrownBy(() -> WebhookSecurityValidator.parseAndValidatePayload(
                "{\"token\":\"{{secret:MY_KEY}}\"}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(WebhookValidationException.class)
                .hasMessageContaining("secret");
    }

    @Test
    void rejectsWhitespaceOrControlCharactersInProvidedSecret() {
        assertThat(WebhookSecurityValidator.validateProvidedSecret("valid_secret_key_1234"))
                .isEqualTo("valid_secret_key_1234");
        assertThatThrownBy(() -> WebhookSecurityValidator.validateProvidedSecret("secret with spaces 1234"))
                .isInstanceOf(WebhookValidationException.class);
        assertThatThrownBy(() -> WebhookSecurityValidator.validateProvidedSecret("secret\nwith\nnewlines123"))
                .isInstanceOf(WebhookValidationException.class);
    }
}
