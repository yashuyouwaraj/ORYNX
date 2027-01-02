package com.orynx.orchestrator.billing;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.notification.NotificationService;
import com.orynx.orchestrator.selfdev.SelfDevService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class Wave5EnterpriseTest {

    @Test
    void billingVerifiesHmacRejectsReplayEnforcesIdempotencyAndQuotas() {
        String stripeSecret = "whsec_test_stripe";
        String rzpSecret = "rzp_test_secret";
        BillingService svc = new BillingService(stripeSecret, rzpSecret);

        String body = "{\"id\":\"evt_1\",\"type\":\"invoice.paid\"}";
        long now = 1_700_000_000L;
        String validSig = "t=" + now + ",v1=" + BillingWebhookVerifier.hmacSha256Hex(stripeSecret, now + "." + body);

        // Valid accepted, repeat duplicate
        var r1 = svc.handleStripeWebhook("evt_1", body, validSig, now);
        assertTrue(r1.accepted());
        assertFalse(r1.duplicate());
        var r2 = svc.handleStripeWebhook("evt_1", body, validSig, now);
        assertTrue(r2.duplicate());

        // Replay outside 300s window rejected
        assertThrows(UnauthorizedException.class, () -> svc.handleStripeWebhook("evt_2", body, validSig, now + 600));

        // Bad Razorpay signature rejected
        assertThrows(UnauthorizedException.class, () -> svc.handleRazorpayWebhook("rzp_1", body, "bad_sig"));

        // Valid Razorpay accepted
        String rzpSig = BillingWebhookVerifier.hmacSha256Hex(rzpSecret, body);
        assertTrue(svc.handleRazorpayWebhook("rzp_1", body, rzpSig).accepted());

        // Server-side quota enforcement
        assertTrue(svc.enforceAndConsumeQuota(42L, 50, 1000));
        assertFalse(svc.enforceAndConsumeQuota(42L, 1, 0));
    }

    @Test
    void notificationsEnforceTenantIsolationAndDeduplication() {
        NotificationService svc = new NotificationService();
        var n1 = svc.emit(1L, 10L, "dup-key", "INFO", "Done", "Mission done");
        var n1dup = svc.emit(1L, 10L, "dup-key", "INFO", "Done", "Mission done");
        assertEquals(n1.notificationId(), n1dup.notificationId());
        assertEquals(1, svc.listForUser(1L).size());
        assertEquals(0, svc.listForUser(2L).size());
        assertThrows(UnauthorizedException.class, () -> svc.markRead(2L, n1.notificationId()));
    }

    @Test
    void selfDevDefaultsDisabledBlocksDestructiveGitAndRequiresHitl() {
        SelfDevService disabled = new SelfDevService(false);
        assertFalse(disabled.isEnabled());
        assertThrows(AgentValidationException.class, () -> disabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/x", "fix bug", "diff", true, true)));

        SelfDevService enabled = new SelfDevService(true);
        assertThrows(SecurityException.class, () -> enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/x", "fix", "git push --force", true, true)));
        assertThrows(SecurityException.class, () -> enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("../outside", "fix", "diff", true, true)));

        var prop = enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/orchestrator-service", "add test", "+1 test", true, true));
        assertTrue(prop.requiresHitl());
        assertEquals("AWAITING_HITL", prop.status());
    }
}
