package com.orynx.orchestrator.webhook;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, Long> {

    Optional<WebhookDelivery> findByTriggerIdAndDeliveryId(Long triggerId, String deliveryId);

    Page<WebhookDelivery> findByTriggerIdOrderByReceivedAtDescIdDesc(Long triggerId, Pageable pageable);
}
