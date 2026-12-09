package com.orynx.orchestrator.form;

import com.orynx.orchestrator.form.dto.FormFieldDefinition;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FormSchemaValidatorTest {

    @Test
    void validatesFormKeyAndSubmissionKey() {
        assertThat(FormSchemaValidator.normalizeAndValidateFormKey("  Lead_Capture-01  "))
                .isEqualTo("lead_capture-01");

        assertThatThrownBy(() -> FormSchemaValidator.normalizeAndValidateFormKey("ab"))
                .isInstanceOf(FormValidationException.class);
        assertThatThrownBy(() -> FormSchemaValidator.normalizeAndValidateFormKey("-bad-start"))
                .isInstanceOf(FormValidationException.class);

        assertThat(FormSchemaValidator.validateSubmissionKey("  sub-123:v1  "))
                .isEqualTo("sub-123:v1");
        assertThatThrownBy(() -> FormSchemaValidator.validateSubmissionKey(null))
                .isInstanceOf(FormValidationException.class)
                .hasMessageContaining("required");
        assertThatThrownBy(() -> FormSchemaValidator.validateSubmissionKey("   "))
                .isInstanceOf(FormValidationException.class);
        assertThatThrownBy(() -> FormSchemaValidator.validateSubmissionKey("k".repeat(97)))
                .isInstanceOf(FormValidationException.class)
                .hasMessageContaining("96");
        assertThatThrownBy(() -> FormSchemaValidator.validateSubmissionKey("bad key"))
                .isInstanceOf(FormValidationException.class);
    }

    @Test
    void validatesFieldSchemaDefinitions() {
        List<FormFieldDefinition> valid = List.of(
                FormFieldDefinition.builder().name("fullName").label("Full Name").type("TEXT").required(true).build(),
                FormFieldDefinition.builder().name("plan").label("Plan").type("select").required(true)
                        .options(List.of("starter", "pro")).build()
        );
        String json = FormSchemaValidator.validateAndSerializeFields(valid);
        List<FormFieldDefinition> roundTrip = FormSchemaValidator.deserializeFields(json);
        assertThat(roundTrip).hasSize(2);
        assertThat(roundTrip.get(0).getType()).isEqualTo("text");

        assertThatThrownBy(() -> FormSchemaValidator.validateAndSerializeFields(List.of(
                FormFieldDefinition.builder().name("x").label("X").type("file").build()
        ))).isInstanceOf(FormValidationException.class).hasMessageContaining("Unsupported field type");

        assertThatThrownBy(() -> FormSchemaValidator.validateAndSerializeFields(List.of(
                FormFieldDefinition.builder().name("dup").label("A").type("text").build(),
                FormFieldDefinition.builder().name("dup").label("B").type("text").build()
        ))).isInstanceOf(FormValidationException.class).hasMessageContaining("Duplicate");

        assertThatThrownBy(() -> FormSchemaValidator.validateAndSerializeFields(List.of(
                FormFieldDefinition.builder().name("plan").label("Plan").type("select").options(List.of()).build()
        ))).isInstanceOf(FormValidationException.class).hasMessageContaining("options");
    }

    @Test
    void validatesSubmissionPayloadTypesRequiredUnknownAndSize() {
        List<FormFieldDefinition> fields = List.of(
                FormFieldDefinition.builder().name("email").label("Email").type("email").required(true).build(),
                FormFieldDefinition.builder().name("seats").label("Seats").type("number").required(true).build(),
                FormFieldDefinition.builder().name("agree").label("Agree").type("boolean").required(false).build(),
                FormFieldDefinition.builder().name("tier").label("Tier").type("select").required(true)
                        .options(List.of("basic", "enterprise")).build()
        );

        byte[] okJson = "{\"email\":\"ops@orynx.io\",\"seats\":5,\"agree\":true,\"tier\":\"enterprise\"}"
                .getBytes(StandardCharsets.UTF_8);
        Map<String, Object> parsed = FormSchemaValidator.parseAndValidateSubmissionPayload(okJson, fields);
        assertThat(parsed).containsEntry("email", "ops@orynx.io")
                .containsEntry("seats", 5)
                .containsEntry("agree", true)
                .containsEntry("tier", "enterprise");

        assertThatThrownBy(() -> FormSchemaValidator.parseAndValidateSubmissionPayload(
                "{\"email\":\"not-an-email\",\"seats\":5,\"tier\":\"basic\"}".getBytes(StandardCharsets.UTF_8),
                fields
        )).isInstanceOf(FormValidationException.class).hasMessageContaining("valid email");

        assertThatThrownBy(() -> FormSchemaValidator.parseAndValidateSubmissionPayload(
                "{\"email\":\"ops@orynx.io\",\"seats\":\"five\",\"tier\":\"basic\"}".getBytes(StandardCharsets.UTF_8),
                fields
        )).isInstanceOf(FormValidationException.class).hasMessageContaining("must be a number");

        assertThatThrownBy(() -> FormSchemaValidator.parseAndValidateSubmissionPayload(
                "{\"email\":\"ops@orynx.io\",\"seats\":5,\"tier\":\"unknown\"}".getBytes(StandardCharsets.UTF_8),
                fields
        )).isInstanceOf(FormValidationException.class).hasMessageContaining("allowed option");

        assertThatThrownBy(() -> FormSchemaValidator.parseAndValidateSubmissionPayload(
                "{\"email\":\"ops@orynx.io\",\"seats\":5,\"tier\":\"basic\",\"extra\":1}".getBytes(StandardCharsets.UTF_8),
                fields
        )).isInstanceOf(FormValidationException.class).hasMessageContaining("Unknown form field");

        assertThatThrownBy(() -> FormSchemaValidator.parseAndValidateSubmissionPayload(
                new byte[FormSchemaValidator.MAX_PAYLOAD_BYTES + 1],
                fields
        )).isInstanceOf(FormValidationException.class).hasMessageContaining("maximum size");
    }
}
