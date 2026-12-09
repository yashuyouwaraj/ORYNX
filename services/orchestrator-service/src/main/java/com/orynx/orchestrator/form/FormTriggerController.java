package com.orynx.orchestrator.form;

import com.orynx.orchestrator.form.dto.CreateFormTriggerRequest;
import com.orynx.orchestrator.form.dto.FormSubmissionResponse;
import com.orynx.orchestrator.form.dto.FormTriggerResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/forms/triggers")
@RequiredArgsConstructor
public class FormTriggerController {

    private final FormTriggerService formTriggerService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public FormTriggerResponse registerTrigger(@Valid @RequestBody CreateFormTriggerRequest request) {
        return formTriggerService.registerTrigger(request);
    }

    @GetMapping
    public Page<FormTriggerResponse> listTriggers(Pageable pageable) {
        return formTriggerService.listTriggers(pageable);
    }

    @GetMapping("/{triggerId}")
    public FormTriggerResponse getTrigger(@PathVariable Long triggerId) {
        return formTriggerService.getTrigger(triggerId);
    }

    @PostMapping("/{triggerId}/enable")
    public FormTriggerResponse enableTrigger(@PathVariable Long triggerId) {
        return formTriggerService.setEnabled(triggerId, true);
    }

    @PostMapping("/{triggerId}/disable")
    public FormTriggerResponse disableTrigger(@PathVariable Long triggerId) {
        return formTriggerService.setEnabled(triggerId, false);
    }

    @DeleteMapping("/{triggerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteTrigger(@PathVariable Long triggerId) {
        formTriggerService.deleteTrigger(triggerId);
    }

    @GetMapping("/{triggerId}/submissions")
    public Page<FormSubmissionResponse> listSubmissions(
            @PathVariable Long triggerId,
            Pageable pageable
    ) {
        return formTriggerService.listSubmissions(triggerId, pageable);
    }
}
