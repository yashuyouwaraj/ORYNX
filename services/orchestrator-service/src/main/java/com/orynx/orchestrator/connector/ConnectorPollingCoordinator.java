package com.orynx.orchestrator.connector;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Lease-based distributed polling coordinator for polling connectors (Gmail, Google Sheets, Google Drive).
 * Claims due subscriptions using PostgreSQL FOR UPDATE SKIP LOCKED, fetches new events,
 * persists durable connector_deliveries (deduplicated via uk_connector_delivery_idemp),
 * and dispatches through ConnectorDeliveryDispatcher.
 */
@Component
@Slf4j
public class ConnectorPollingCoordinator {

    private final ConnectorDeliveryStore deliveryStore;
    private final ConnectorSubscriptionRepository subscriptionRepository;
    private final ConnectorConnectionRepository connectionRepository;
    private final ConnectorDeliveryRepository deliveryRepository;
    private final ConnectorDeliveryDispatcher deliveryDispatcher;
    private final GoogleOAuthService googleOAuthService;
    private final Map<ConnectorProviderType, ConnectorProviderHandler> handlers;

    @Value("${orynx.connectors.polling.enabled:true}")
    private boolean pollingEnabled = true;

    @Value("${orynx.connectors.polling.batch-size:10}")
    private int batchSize = 10;

    @Value("${orynx.connectors.polling.lease-seconds:45}")
    private long leaseSeconds = 45L;

    public ConnectorPollingCoordinator(
            ConnectorDeliveryStore deliveryStore,
            ConnectorSubscriptionRepository subscriptionRepository,
            ConnectorConnectionRepository connectionRepository,
            ConnectorDeliveryRepository deliveryRepository,
            ConnectorDeliveryDispatcher deliveryDispatcher,
            GoogleOAuthService googleOAuthService,
            List<ConnectorProviderHandler> handlerList
    ) {
        this.deliveryStore = deliveryStore;
        this.subscriptionRepository = subscriptionRepository;
        this.connectionRepository = connectionRepository;
        this.deliveryRepository = deliveryRepository;
        this.deliveryDispatcher = deliveryDispatcher;
        this.googleOAuthService = googleOAuthService;
        this.handlers = handlerList.stream()
                .collect(Collectors.toMap(ConnectorProviderHandler::providerType, Function.identity()));
    }

    @Scheduled(fixedDelayString = "${orynx.connectors.polling.interval-ms:5000}")
    public void pollCycle() {
        if (!pollingEnabled) return;
        pollOnce("poll-worker-" + UUID.randomUUID().toString().substring(0, 8));
    }

    public int pollOnce(String workerId) {
        List<Long> subIds = deliveryStore.claimDuePollingSubscriptions(workerId, batchSize, leaseSeconds);
        int eventsIngested = 0;
        for (Long subId : subIds) {
            eventsIngested += processSubscriptionPoll(subId, workerId);
        }
        return eventsIngested;
    }

    int processSubscriptionPoll(Long subscriptionId, String workerId) {
        ConnectorSubscription sub = subscriptionRepository.findById(subscriptionId).orElse(null);
        if (sub == null) {
            return 0;
        }
        String nextCursor = sub.getPollCursorJson();
        String lastError = null;
        int ingested = 0;
        try {
            ConnectorProviderHandler handler = handlers.get(sub.getProvider());
            if (handler == null || handler.deliveryMode() != ConnectorProviderHandler.DeliveryMode.POLLING) {
                return 0;
            }
            ConnectorConnection conn = connectionRepository.findById(sub.getConnectionId())
                    .orElseThrow(() -> new ConnectorNotFoundException("Connection not found: " + sub.getConnectionId()));
            if (conn.getStatus() != ConnectorConnectionStatus.ACTIVE) {
                throw new ConnectorUnauthorizedException("Connection is not active (" + conn.getStatus() + ")");
            }

            String accessToken = googleOAuthService.getValidAccessToken(conn);
            ConnectorProviderHandler.PollResult result = handler.pollNewEvents(sub, conn, accessToken);
            if (result.updatedCursorJson() != null) {
                nextCursor = result.updatedCursorJson();
            }

            for (ConnectorProviderHandler.NormalizedEvent event : result.events()) {
                Long deliveryId = persistIdempotently(sub, event);
                if (deliveryId != null) {
                    ingested++;
                    deliveryDispatcher.dispatchById(deliveryId);
                }
            }
        } catch (Exception e) {
            lastError = e.getMessage();
            log.warn("Polling failed for subscription {} ({}): {}",
                    subscriptionId, sub.getProvider(), lastError);
        } finally {
            Instant nextPollAt = Instant.now().plusSeconds(Math.max(15, sub.getPollIntervalSeconds()));
            deliveryStore.releasePollLease(subscriptionId, workerId, nextPollAt, nextCursor, lastError);
        }
        return ingested;
    }

    private Long persistIdempotently(ConnectorSubscription sub, ConnectorProviderHandler.NormalizedEvent event) {
        try {
            String payloadJson = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(event.normalizedPayload());
            ConnectorDelivery delivery = ConnectorDelivery.builder()
                    .subscriptionId(sub.getId())
                    .userId(sub.getUserId())
                    .provider(sub.getProvider())
                    .eventType(event.eventType())
                    .externalEventId(event.externalEventId())
                    .status(ConnectorDeliveryStatus.ACCEPTED)
                    .normalizedPayloadJson(payloadJson)
                    .maxAttempts(5)
                    .nextAttemptAt(Instant.now())
                    .build();
            return deliveryRepository.saveAndFlush(delivery).getId();
        } catch (DataIntegrityViolationException duplicate) {
            return null;
        } catch (Exception e) {
            throw new RuntimeException("Failed to persist polled connector event: " + e.getMessage(), e);
        }
    }
}
