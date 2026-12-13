package com.orynx.orchestrator.webhook;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orynx.webhooks.poller.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class WebhookDeliveryPoller {

    private final WebhookDeliveryDispatcher dispatcher;

    @Scheduled(fixedDelayString = "${orynx.webhooks.poll-interval-ms:2000}")
    public void poll() {
        try {
            int dispatched = dispatcher.pollAndDispatchOnce();
            if (dispatched > 0) {
                log.debug("Webhook delivery poller dispatched {} deliveries", dispatched);
            }
        } catch (Exception ex) {
            log.error("Webhook delivery recovery polling cycle failed: {}", ex.getMessage(), ex);
        }
    }
}