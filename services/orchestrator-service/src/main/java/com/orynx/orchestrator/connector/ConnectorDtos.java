package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ConnectorDtos {

    private ConnectorDtos() {}

    public record ProviderDescriptorResponse(
            String provider,
            String displayName,
            String status,
            String deliveryMode,
            List<String> authTypes,
            List<String> supportedEvents,
            String notes
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record CreateConnectionRequest(
            @NotNull ConnectorProviderType provider,
            @NotBlank String displayName,
            @NotBlank String externalAccountId,
            @NotNull ConnectorAuthType authType,
            List<String> scopes,
            Map<String, Object> credentials,
            Map<String, Object> metadata
    ) {}

    public record ConnectionResponse(
            Long id,
            Long userId,
            ConnectorProviderType provider,
            String displayName,
            String externalAccountId,
            ConnectorAuthType authType,
            List<String> scopes,
            Map<String, Object> metadata,
            ConnectorConnectionStatus status,
            Instant tokenExpiresAt,
            Instant lastRefreshedAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record OAuthAuthorizeResponse(
            ConnectorProviderType provider,
            String authorizationUrl
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record CreateSubscriptionRequest(
            @NotNull Long connectionId,
            @NotNull Long workflowId,
            @NotBlank String eventType,
            Map<String, Object> config,
            String signingSecret,
            @Min(15) Integer pollIntervalSeconds
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record UpdateSubscriptionRequest(
            Long workflowId,
            String eventType,
            Map<String, Object> config,
            @Min(15) Integer pollIntervalSeconds
    ) {}

    public record SubscriptionResponse(
            Long id,
            Long userId,
            Long connectionId,
            Long workflowId,
            ConnectorProviderType provider,
            String subscriptionKey,
            String eventType,
            Map<String, Object> config,
            String ingressPath,
            int pollIntervalSeconds,
            Instant nextPollAt,
            boolean enabled,
            ConnectorSubscriptionStatus status,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            /** Returned ONCE on create or rotate-secret for webhook providers; always null on GET/list/update. */
            String signingSecret
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record TestSubscriptionRequest(
            Map<String, Object> sampleOverrides
    ) {}

    public record TestSubscriptionResponse(
            boolean valid,
            ConnectorProviderType provider,
            String eventType,
            Map<String, Object> normalizedPayload,
            List<String> issues
    ) {}

    public record DeliveryResponse(
            Long id,
            Long subscriptionId,
            ConnectorProviderType provider,
            String eventType,
            String externalEventId,
            ConnectorDeliveryStatus status,
            Long executionId,
            int attemptCount,
            int maxAttempts,
            Instant nextAttemptAt,
            String failureReason,
            Instant receivedAt,
            Instant dispatchedAt
    ) {}

    public record IngressResponse(
            String status,
            String deliveryId,
            Long executionId,
            boolean duplicate,
            String message
    ) {}
}
