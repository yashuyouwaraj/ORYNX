package com.orynx.orchestrator.billing;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.notification.NotificationEntity;
import com.orynx.orchestrator.notification.NotificationRepository;
import com.orynx.orchestrator.notification.NotificationService;
import com.orynx.orchestrator.selfdev.SelfDevProposalEntity;
import com.orynx.orchestrator.selfdev.SelfDevProposalRepository;
import com.orynx.orchestrator.selfdev.SelfDevService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Wave5EnterpriseTest {

    @Test
    void billingUsesDurableReposForHmacReplayIdempotencyAndAtomicQuotas() {
        BillingSubscriptionRepository subRepo = mock(BillingSubscriptionRepository.class);
        BillingWebhookEventRepository whRepo = mock(BillingWebhookEventRepository.class);

        Map<Long, BillingSubscriptionEntity> subs = new HashMap<>();
        Set<String> seen = new HashSet<>();

        when(subRepo.findByOrgRefId(anyLong())).thenAnswer(inv -> Optional.ofNullable(subs.get(inv.getArgument(0))));
        when(subRepo.saveAndFlush(any(BillingSubscriptionEntity.class))).thenAnswer(inv -> {
            BillingSubscriptionEntity e = inv.getArgument(0);
            subs.put(e.getOrgRefId(), e);
            return e;
        });
        when(subRepo.tryConsumeQuota(anyLong(), anyInt(), anyLong(), anyLong())).thenAnswer(inv -> {
            BillingSubscriptionEntity e = subs.get(inv.<Long>getArgument(0));
            int m = inv.getArgument(1);
            long t = inv.getArgument(2);
            if (e != null && e.getMissionsUsed() + m <= e.getMonthlyMissionQuota()
                    && e.getTokensUsed() + t <= e.getMonthlyTokenQuota()) {
                e.setMissionsUsed(e.getMissionsUsed() + m);
                e.setTokensUsed(e.getTokensUsed() + t);
                return 1;
            }
            return 0;
        });
        when(whRepo.existsByProviderAndEventId(anyString(), anyString())).thenAnswer(inv ->
                seen.contains(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(whRepo.saveAndFlush(any(BillingWebhookEventEntity.class))).thenAnswer(inv -> {
            BillingWebhookEventEntity e = inv.getArgument(0);
            if (!seen.add(e.getProvider() + ":" + e.getEventId())) {
                throw new DataIntegrityViolationException("duplicate");
            }
            return e;
        });

        String stripeSecret = "whsec_test_stripe";
        String rzpSecret = "rzp_test_secret";
        BillingService svc = new BillingService(subRepo, whRepo, stripeSecret, rzpSecret);

        String body = "{\"id\":\"evt_1\",\"type\":\"invoice.paid\"}";
        long now = 1_700_000_000L;
        String validSig = "t=" + now + ",v1=" + BillingWebhookVerifier.hmacSha256Hex(stripeSecret, now + "." + body);

        assertFalse(svc.handleStripeWebhook("evt_1", body, validSig, now).duplicate());
        assertTrue(svc.handleStripeWebhook("evt_1", body, validSig, now).duplicate());
        assertThrows(UnauthorizedException.class, () -> svc.handleStripeWebhook("evt_2", body, validSig, now + 600));
        assertThrows(UnauthorizedException.class, () -> svc.handleRazorpayWebhook("rzp_1", body, "bad_sig"));

        String rzpSig = BillingWebhookVerifier.hmacSha256Hex(rzpSecret, body);
        assertTrue(svc.handleRazorpayWebhook("rzp_1", body, rzpSig).accepted());

        assertTrue(svc.enforceAndConsumeQuota(42L, 50, 1000));
        assertFalse(svc.enforceAndConsumeQuota(42L, 1, 0));
    }

    @Test
    void notificationsUseDurableReposForTenantIsolationAndDedup() {
        NotificationRepository repo = mock(NotificationRepository.class);
        Map<String, NotificationEntity> db = new HashMap<>();

        when(repo.findByUserIdAndDedupKey(anyLong(), anyString())).thenAnswer(inv ->
                db.values().stream()
                        .filter(n -> Objects.equals(n.getUserId(), inv.getArgument(0))
                                && Objects.equals(n.getDedupKey(), inv.getArgument(1)))
                        .findFirst());
        when(repo.saveAndFlush(any(NotificationEntity.class))).thenAnswer(inv -> {
            NotificationEntity e = inv.getArgument(0);
            db.put(e.getNotificationId(), e);
            return e;
        });
        when(repo.save(any(NotificationEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(repo.findByNotificationId(anyString())).thenAnswer(inv -> Optional.ofNullable(db.get(inv.getArgument(0))));
        when(repo.findByUserIdOrderByCreatedAtDescIdDesc(anyLong())).thenAnswer(inv ->
                db.values().stream().filter(n -> Objects.equals(n.getUserId(), inv.getArgument(0))).toList());

        NotificationService svc = new NotificationService(repo);
        var n1 = svc.emit(1L, 10L, "dup-key", "INFO", "Done", "Mission done");
        var n1dup = svc.emit(1L, 10L, "dup-key", "INFO", "Done", "Mission done");
        assertEquals(n1.notificationId(), n1dup.notificationId());
        assertEquals(1, svc.listForUser(1L).size());
        assertEquals(0, svc.listForUser(2L).size());
        assertThrows(UnauthorizedException.class, () -> svc.markRead(2L, n1.notificationId()));
    }

    @Test
    void selfDevPersistsProposalsDisabledByDefaultAndBlocksDestructiveGit() {
        SelfDevProposalRepository repo = mock(SelfDevProposalRepository.class);
        Map<String, SelfDevProposalEntity> db = new HashMap<>();
        when(repo.save(any(SelfDevProposalEntity.class))).thenAnswer(inv -> {
            SelfDevProposalEntity e = inv.getArgument(0);
            db.put(e.getProposalId(), e);
            return e;
        });
        when(repo.findByProposalId(anyString())).thenAnswer(inv -> Optional.ofNullable(db.get(inv.getArgument(0))));

        SelfDevService disabled = new SelfDevService(repo, false);
        assertFalse(disabled.isEnabled());
        assertThrows(AgentValidationException.class, () -> disabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/x", "fix bug", "diff", true, true)));

        SelfDevService enabled = new SelfDevService(repo, true);
        assertThrows(SecurityException.class, () -> enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/x", "fix", "git push --force", true, true)));
        assertThrows(SecurityException.class, () -> enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("../outside", "fix", "diff", true, true)));

        var prop = enabled.submitProposal(
                1L, new SelfDevService.SelfDevProposalRequest("services/orchestrator-service", "add test", "+1 test", true, true));
        assertTrue(prop.requiresHitl());
        assertEquals("AWAITING_HITL", prop.status());
        assertThrows(UnauthorizedException.class, () -> enabled.getProposal(2L, prop.proposalId()));
    }
}
