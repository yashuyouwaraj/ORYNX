package com.orynx.orchestrator.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutionIdempotencyKeyValidatorTest {

    @Test
    void nullHeaderReturnsNull() {
        assertThat(ExecutionIdempotencyKeyValidator.normalizeAndValidate(null)).isNull();
    }

    @Test
    void trimsAndAcceptsValidKeys() {
        assertThat(ExecutionIdempotencyKeyValidator.normalizeAndValidate("  req-123_abc.45:v1/run  "))
                .isEqualTo("req-123_abc.45:v1/run");
        assertThat(ExecutionIdempotencyKeyValidator.normalizeAndValidate("a")).isEqualTo("a");

        String maxLen = "x".repeat(ExecutionIdempotencyKeyValidator.MAX_LENGTH);
        assertThat(ExecutionIdempotencyKeyValidator.normalizeAndValidate(maxLen)).isEqualTo(maxLen);
    }

    @Test
    void rejectsBlankOversizedAndInvalidKeys() {
        assertThatThrownBy(() -> ExecutionIdempotencyKeyValidator.normalizeAndValidate(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank");

        assertThatThrownBy(() -> ExecutionIdempotencyKeyValidator.normalizeAndValidate("   \t "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank");

        String oversized = "k".repeat(ExecutionIdempotencyKeyValidator.MAX_LENGTH + 1);
        assertThatThrownBy(() -> ExecutionIdempotencyKeyValidator.normalizeAndValidate(oversized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not exceed 128");

        assertThatThrownBy(() -> ExecutionIdempotencyKeyValidator.normalizeAndValidate("bad key"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid characters");

        assertThatThrownBy(() -> ExecutionIdempotencyKeyValidator.normalizeAndValidate("bad\r\nkey"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid characters");
    }
}
