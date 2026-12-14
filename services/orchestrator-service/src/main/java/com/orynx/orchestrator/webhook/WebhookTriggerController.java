package com.orynx.orchestrator.webhook;

import com.orynx.orchestrator.webhook.dto.CreateWebhookTriggerRequest;
import com.orynx.orchestrator.webhook.dto.UpdateWebhookTriggerRequest;
import com.orynx.orchestrator.webhook.dto.WebhookDeliveryResponse;
import com.orynx.orchestrator.webhook.dto.WebhookTriggerResponse;
import com.orynx.orchestrator.webhook.dto.WebhookTriggerTestRequest;
import com.orynx.orchestrator.webhook.dto.WebhookTriggerTestResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/webhooks/triggers")
@RequiredArgsConstructor
public class WebhookTriggerController {

    private final WebhookService webhookService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public WebhookTriggerResponse registerTrigger(@Valid @RequestBody CreateWebhookTriggerRequest request) {
        return webhookService.registerTrigger(request);
    }

    @GetMapping
    public Page<WebhookTriggerResponse> listTriggers(Pageable pageable) {
        return webhookService.listTriggers(pageable);
    }

    @GetMapping("/{triggerId}")
    public WebhookTriggerResponse getTrigger(@PathVariable Long triggerId) {
        return webhookService.getTrigger(triggerId);
    }

    @PostMapping("/{triggerId}/enable")
    public WebhookTriggerResponse enableTrigger(@PathVariable Long triggerId) {
        return webhookService.setEnabled(triggerId, true);
    }

    @PostMapping("/{triggerId}/disable")
    public WebhookTriggerResponse disableTrigger(@PathVariable Long triggerId) {
        return webhookService.setEnabled(triggerId, false);
    }

    @DeleteMapping("/{triggerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteTrigger(@PathVariable Long triggerId) {
        webhookService.deleteTrigger(triggerId);
    }

    @PutMapping("/{triggerId}")
    public WebhookTriggerResponse updateTrigger(
            @PathVariable Long triggerId,
            @Valid @RequestBody UpdateWebhookTriggerRequest request
    ) {
        return webhookService.updateTrigger(triggerId, request);
    }

    @PostMapping("/{triggerId}/rotate-secret")
    public WebhookTriggerResponse rotateSecret(@PathVariable Long triggerId) {
        return webhookService.rotateSecret(triggerId);
    }

    @GetMapping("/{triggerId}/deliveries")
    public Page<WebhookDeliveryResponse> listDeliveries(
            @PathVariable Long triggerId,
            Pageable pageable
    ) {
        return webhookService.listDeliveries(triggerId, pageable);
    }

    @PostMapping("/{triggerId}/test")
    public WebhookTriggerTestResponse testTrigger(
            @PathVariable Long triggerId,
            @RequestBody(required = false) WebhookTriggerTestRequest request
    ) {
        return webhookService.testTrigger(triggerId, request);
    }
}
