package com.orynx.orchestrator.billing;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/billing")
@RequiredArgsConstructor
public class BillingController {

    private final BillingService billingService;
    private final EnterpriseService enterpriseService;

    @GetMapping("/orgs/{orgKey}/subscription")
    public ResponseEntity<BillingService.SubscriptionState> getSubscription(@PathVariable String orgKey) {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        Long orgRefId = enterpriseService.resolveOrgForCreate(userId, orgKey);
        return ResponseEntity.ok(billingService.getOrCreateFree(orgRefId));
    }

    @PostMapping("/webhooks/stripe")
    public ResponseEntity<BillingService.WebhookProcessResult> stripeWebhook(
            @RequestHeader(value = "Stripe-Signature", required = false) String signature,
            @RequestHeader(value = "X-Event-Id", defaultValue = "evt-unknown") String eventId,
            @RequestBody String rawBody
    ) {
        return ResponseEntity.ok(billingService.handleStripeWebhook(
                eventId, rawBody, signature, BillingWebhookVerifier.nowEpochSeconds()));
    }

    @PostMapping("/webhooks/razorpay")
    public ResponseEntity<BillingService.WebhookProcessResult> razorpayWebhook(
            @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature,
            @RequestHeader(value = "X-Razorpay-Event-Id", defaultValue = "rzp-unknown") String eventId,
            @RequestBody String rawBody
    ) {
        return ResponseEntity.ok(billingService.handleRazorpayWebhook(eventId, rawBody, signature));
    }
}
