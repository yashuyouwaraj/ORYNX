package com.orynx.orchestrator.billing;

import com.orynx.orchestrator.artifact.MinioObjectStorageClient;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;

/**
 * Durable PostgreSQL-backed Stripe/Razorpay billing state, idempotent webhook ingestion,
 * and atomic multi-instance safe quota enforcement.
 * Never trusts browser-provided payment status; never logs raw webhook payloads.
 */
@Service
public class BillingService {

    public record SubscriptionState(
            Long orgRefId,
            String planCode,
            String provider,
            String status,
            int monthlyMissionQuota,
            long monthlyTokenQuota,
            int missionsUsed,
            long tokensUsed
    ) {}

    public record WebhookProcessResult(boolean accepted, boolean duplicate, String provider, String eventId) {}

    private final BillingSubscriptionRepository subscriptionRepository;
    private final BillingWebhookEventRepository webhookEventRepository;
    private final String stripeWebhookSecret;
    private final String razorpayWebhookSecret;

    @Autowired
    public BillingService(
            BillingSubscriptionRepository subscriptionRepository,
            BillingWebhookEventRepository webhookEventRepository,
            @Value("${orynx.billing.stripe.webhook-secret:}") String stripeWebhookSecret,
            @Value("${orynx.billing.razorpay.webhook-secret:}") String razorpayWebhookSecret
    ) {
        this.subscriptionRepository = subscriptionRepository;
        this.webhookEventRepository = webhookEventRepository;
        this.stripeWebhookSecret = stripeWebhookSecret;
        this.razorpayWebhookSecret = razorpayWebhookSecret;
    }

    @Transactional
    public SubscriptionState getOrCreateFree(Long orgRefId) {
        return toState(findOrCreateFreeEntity(orgRefId));
    }

    @Transactional
    public boolean enforceAndConsumeQuota(Long orgRefId, int missionDelta, long tokenDelta) {
        findOrCreateFreeEntity(orgRefId);
        int updated = subscriptionRepository.tryConsumeQuota(
                orgRefId, missionDelta, tokenDelta, System.currentTimeMillis()
        );
        return updated == 1;
    }

    @Transactional
    public WebhookProcessResult handleStripeWebhook(String eventId, String rawBody, String signatureHeader, long nowEpochSeconds) {
        if (!BillingWebhookVerifier.verifyStripeSignature(rawBody, signatureHeader, stripeWebhookSecret, nowEpochSeconds)) {
            throw new UnauthorizedException("Invalid or expired Stripe webhook signature");
        }
        return recordWebhookIdempotent("STRIPE", eventId, "stripe.event", rawBody);
    }

    @Transactional
    public WebhookProcessResult handleRazorpayWebhook(String eventId, String rawBody, String signatureHeader) {
        if (!BillingWebhookVerifier.verifyRazorpaySignature(rawBody, signatureHeader, razorpayWebhookSecret)) {
            throw new UnauthorizedException("Invalid Razorpay webhook signature");
        }
        return recordWebhookIdempotent("RAZORPAY", eventId, "razorpay.event", rawBody);
    }

    private WebhookProcessResult recordWebhookIdempotent(String provider, String eventId, String eventType, String rawBody) {
        String safeEventId = (eventId != null && !eventId.isBlank()) ? eventId.trim() : "unknown";
        if (webhookEventRepository.existsByProviderAndEventId(provider, safeEventId)) {
            return new WebhookProcessResult(true, true, provider, safeEventId);
        }
        String payloadHash = MinioObjectStorageClient.sha256Hex(
                (rawBody != null ? rawBody : "").getBytes(StandardCharsets.UTF_8)
        );
        try {
            webhookEventRepository.saveAndFlush(BillingWebhookEventEntity.builder()
                    .provider(provider)
                    .eventId(safeEventId)
                    .eventType(eventType)
                    .payloadSha256(payloadHash)
                    .receivedAt(System.currentTimeMillis())
                    .build());
            return new WebhookProcessResult(true, false, provider, safeEventId);
        } catch (DataIntegrityViolationException ex) {
            return new WebhookProcessResult(true, true, provider, safeEventId);
        }
    }

    private BillingSubscriptionEntity findOrCreateFreeEntity(Long orgRefId) {
        return subscriptionRepository.findByOrgRefId(orgRefId).orElseGet(() -> {
            long now = System.currentTimeMillis();
            try {
                return subscriptionRepository.saveAndFlush(BillingSubscriptionEntity.builder()
                        .orgRefId(orgRefId)
                        .planCode("FREE")
                        .provider("NONE")
                        .status("ACTIVE")
                        .monthlyMissionQuota(50)
                        .monthlyTokenQuota(100_000L)
                        .missionsUsed(0)
                        .tokensUsed(0L)
                        .createdAt(now)
                        .updatedAt(now)
                        .build());
            } catch (DataIntegrityViolationException ex) {
                return subscriptionRepository.findByOrgRefId(orgRefId)
                        .orElseThrow(() -> ex);
            }
        });
    }

    private static SubscriptionState toState(BillingSubscriptionEntity e) {
        return new SubscriptionState(
                e.getOrgRefId(), e.getPlanCode(), e.getProvider(), e.getStatus(),
                e.getMonthlyMissionQuota(), e.getMonthlyTokenQuota(),
                e.getMissionsUsed(), e.getTokensUsed()
        );
    }
}
