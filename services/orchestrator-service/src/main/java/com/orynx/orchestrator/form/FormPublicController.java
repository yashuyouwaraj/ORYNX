package com.orynx.orchestrator.form;

import com.orynx.orchestrator.form.dto.FormSubmitResponse;
import com.orynx.orchestrator.form.dto.PublicFormMetadataResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/forms")
@RequiredArgsConstructor
public class FormPublicController {

    private final FormTriggerService formTriggerService;

    @GetMapping("/public/{formKey}")
    public PublicFormMetadataResponse getPublicForm(@PathVariable String formKey) {
        return formTriggerService.getPublicForm(formKey);
    }

    @PostMapping("/submit/{formKey}")
    public ResponseEntity<FormSubmitResponse> submitForm(
            @PathVariable String formKey,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBody
    ) {
        FormSubmitResponse response = formTriggerService.submitForm(formKey, idempotencyKey, rawBody);
        HttpStatus status = response.isDuplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(response);
    }
}
