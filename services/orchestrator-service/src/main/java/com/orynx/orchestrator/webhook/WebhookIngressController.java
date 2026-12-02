package com.orynx.orchestrator.webhook;

import com.orynx.orchestrator.webhook.dto.WebhookIngressResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/webhooks/ingest")
@RequiredArgsConstructor
public class WebhookIngressController {

    private final WebhookService webhookService;

    @PostMapping("/{triggerKey}")
    public ResponseEntity<WebhookIngressResponse> ingest(
            @PathVariable String triggerKey,
            @RequestHeader(value = "X-Webhook-Signature", required = false) String signature,
            @RequestHeader(value = "X-Webhook-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Webhook-Delivery", required = false) String deliveryId,
            @RequestHeader(value = "X-Webhook-Event", required = false) String eventType,
            @RequestBody(required = false) byte[] rawBody
    ) {
        WebhookIngressResponse response = webhookService.ingestWebhook(
                triggerKey, signature, timestamp, deliveryId, eventType, rawBody
        );
        HttpStatus status = response.isDuplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(response);
    }
}
