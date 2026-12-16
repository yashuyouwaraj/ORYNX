package com.orynx.orchestrator.connector;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orynx.connectors.poller.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class ConnectorDeliveryPoller {

    private final ConnectorDeliveryDispatcher dispatcher;

    @Scheduled(fixedDelayString = "${orynx.connectors.poller.interval-ms:2000}")
    public void poll() {
        try {
            int count = dispatcher.pollAndDispatchOnce();
            if (count > 0) {
                log.debug("ConnectorDeliveryPoller dispatched {} deliveries", count);
            }
        } catch (Exception e) {
            log.warn("ConnectorDeliveryPoller cycle failed: {}", e.getMessage());
        }
    }
}
