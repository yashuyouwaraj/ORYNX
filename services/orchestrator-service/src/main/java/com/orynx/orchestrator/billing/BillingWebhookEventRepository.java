package com.orynx.orchestrator.billing;

import org.springframework.data.jpa.repository.JpaRepository;

public interface BillingWebhookEventRepository extends JpaRepository<BillingWebhookEventEntity, Long> {

    boolean existsByProviderAndEventId(String provider, String eventId);
}
