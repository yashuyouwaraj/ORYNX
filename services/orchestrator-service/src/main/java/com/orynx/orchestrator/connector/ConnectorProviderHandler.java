package com.orynx.orchestrator.connector;

import java.util.List;
import java.util.Map;

/**
 * Shared provider abstraction for all Phase 2 native app connectors.
 * Isolates authentication, config validation, webhook verification, polling,
 * payload normalization, and safe test-event generation behind one contract.
 */
public interface ConnectorProviderHandler {

    enum DeliveryMode {
        WEBHOOK,
        POLLING
    }

    record NormalizedEvent(
            String externalEventId,
            String eventType,
            Map<String, Object> normalizedPayload
    ) {}

    record PollResult(
            List<NormalizedEvent> events,
            String updatedCursorJson
    ) {}

    record WebhookHandleResult(
            boolean challengeResponse,
            String challengeBody,
            boolean accepted,
            String ignoreReason,
            NormalizedEvent normalizedEvent
    ) {}

    ConnectorProviderType providerType();

    String displayName();

    DeliveryMode deliveryMode();

    List<ConnectorAuthType> supportedAuthTypes();

    List<String> supportedEvents();

    void validateEventAndConfig(String eventType, Map<String, Object> config);

    default WebhookHandleResult handleWebhook(
            ConnectorSubscription subscription,
            String signingSecret,
            Map<String, String> headers,
            byte[] rawBody
    ) {
        throw new ConnectorValidationException(providerType() + " does not support webhook ingress");
    }

    default PollResult pollNewEvents(
            ConnectorSubscription subscription,
            ConnectorConnection connection,
            String accessToken
    ) {
        throw new ConnectorValidationException(providerType() + " does not support polling");
    }

    Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides);
}
