package com.orynx.orchestrator.capability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CapabilitySchemaValidatorTest {

    @Test
    void normalizesValidKeyVersionAndTokens() {
        assertThat(CapabilitySchemaValidator.normalizeAndValidateKey("  HTTP.Call-V1 "))
                .isEqualTo("http.call-v1");
        assertThat(CapabilitySchemaValidator.normalizeAndValidateVersion(" 1.10.2 "))
                .isEqualTo("1.10.2");
        assertThat(CapabilitySchemaValidator.normalizeAndValidateToken(" task_handler ", "category"))
                .isEqualTo("TASK_HANDLER");
    }

    @Test
    void rejectsInvalidKeyOrVersion() {
        assertThatThrownBy(() -> CapabilitySchemaValidator.normalizeAndValidateKey("ab"))
                .isInstanceOf(CapabilityValidationException.class);
        assertThatThrownBy(() -> CapabilitySchemaValidator.normalizeAndValidateKey("bad/key"))
                .isInstanceOf(CapabilityValidationException.class);
        assertThatThrownBy(() -> CapabilitySchemaValidator.normalizeAndValidateVersion("1.2"))
                .isInstanceOf(CapabilityValidationException.class);
        assertThatThrownBy(() -> CapabilitySchemaValidator.normalizeAndValidateVersion("v1.2.3"))
                .isInstanceOf(CapabilityValidationException.class);
    }

    @Test
    void comparesSemverNumerically() {
        assertThat(CapabilitySchemaValidator.compareSemver("1.10.0", "1.2.0")).isGreaterThan(0);
        assertThat(CapabilitySchemaValidator.compareSemver("2.0.0", "1.99.99")).isGreaterThan(0);
        assertThat(CapabilitySchemaValidator.compareSemver("1.2.3", "1.2.3")).isZero();
    }

    @Test
    void rejectsSecretSyntaxOversizedAndDeepJson() {
        assertThatThrownBy(() -> CapabilitySchemaValidator.validateJsonObject(
                "{\"token\":\"{{secret:API_KEY}}\"}",
                "inputSchemaJson",
                CapabilitySchemaValidator.MAX_SCHEMA_BYTES))
                .isInstanceOf(CapabilityValidationException.class)
                .hasMessageContaining("secret");

        assertThatThrownBy(() -> CapabilitySchemaValidator.validateJsonObject(
                "[1,2,3]",
                "inputSchemaJson",
                CapabilitySchemaValidator.MAX_SCHEMA_BYTES))
                .isInstanceOf(CapabilityValidationException.class);

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            deep.append("{\"a\":");
        }
        deep.append("1");
        for (int i = 0; i < 9; i++) {
            deep.append("}");
        }
        assertThatThrownBy(() -> CapabilitySchemaValidator.validateJsonObject(
                deep.toString(),
                "inputSchemaJson",
                CapabilitySchemaValidator.MAX_SCHEMA_BYTES))
                .isInstanceOf(CapabilityValidationException.class)
                .hasMessageContaining("nesting depth");

        String large = "{\"k\":\"" + "x".repeat(CapabilitySchemaValidator.MAX_METADATA_BYTES + 10) + "\"}";
        assertThatThrownBy(() -> CapabilitySchemaValidator.validateJsonObject(
                large,
                "metadataJson",
                CapabilitySchemaValidator.MAX_METADATA_BYTES))
                .isInstanceOf(CapabilityValidationException.class)
                .hasMessageContaining("maximum size");
    }
}
