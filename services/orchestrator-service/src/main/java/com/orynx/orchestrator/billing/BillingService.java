package com.orynx.orchestrator.billing;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional Stripe/Razorpay billing state, idempotent webhook ingestion, and server-side quota enforcement.
 * Never trusts browser-provided payment status; live credentials are optional for local development.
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

    private final String stripeWebhookSecret;
    private final String razorpayWebhookSecret;
    private final Map<Long, SubscriptionState> subscriptions = new ConcurrentHashMap<>();
    private final Set<String> processedWebhookKeys = ConcurrentHashMap.newKeySet();

    public BillingService(
            @Value("${orynx.billing.stripe.webhook-secret:}") String stripeWebhookSecret,
            @Value("${orynx.billing.razorpay.webhook-secret:}") String razorpayWebhookSecret
    ) {
        this.stripeWebhookSecret = stripeWebhookSecret;
        this.razorpayWebhookSecret = razorpayWebhookSecret;
    }

    public SubscriptionState getOrCreateFree(Long orgRefId) {
        return subscriptions.computeIfAbsent(orgRefId, id ->
                new SubscriptionState(id, "FREE", "NONE", "ACTIVE", 50, 100_000L, 0, 0L));
    }

    public boolean enforceAndConsumeQuota(Long orgRefId, int missionDelta, long tokenDelta) {
        SubscriptionState cur = getOrCreateFree(orgRefId);
        if (!"ACTIVE".equals(cur.status()) && !"TRIALING".equals(cur.status())) {
            return false;
        }
        if (cur.missionsUsed() + missionDelta > cur.monthlyMissionQuota()
                || cur.tokensUsed() + tokenDelta > cur.monthlyTokenQuota()) {
            return false;
        }
        subscriptions.put(orgRefId, new SubscriptionState(
                cur.orgRefId(), cur.planCode(), cur.provider(), cur.status(),
                cur.monthlyMissionQuota(), cur.monthlyTokenQuota(),
                cur.missionsUsed() + missionDelta, cur.tokensUsed() + tokenDelta
        ));
        return true;
    }

    public WebhookProcessResult handleStripeWebhook(String eventId, String rawBody, String signatureHeader, long nowEpochSeconds) {
        if (!BillingWebhookVerifier.verifyStripeSignature(rawBody, signatureHeader, stripeWebhookSecret, nowEpochSeconds)) {
            throw new UnauthorizedException("Invalid or expired Stripe webhook signature");
        }
        boolean added = processedWebhookKeys.add("STRIPE:" + eventId);
        return new WebhookProcessResult(true, !added, "STRIPE", eventId);
    }

    public WebhookProcessResult handleRazorpayWebhook(String eventId, String rawBody, String signatureHeader) {
        if (!BillingWebhookVerifier.verifyRazorpaySignature(rawBody, signatureHeader, razorpayWebhookSecret)) {
            throw new UnauthorizedException("Invalid Razorpay webhook signature");
        }
        boolean added = processedWebhookKeys.add("RAZORPAY:" + eventId);
        return new WebhookProcessResult(true, !added, "RAZORPAY", eventId);
    }
}
