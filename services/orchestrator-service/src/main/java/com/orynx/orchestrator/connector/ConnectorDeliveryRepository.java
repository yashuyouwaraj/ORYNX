package com.orynx.orchestrator.connector;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ConnectorDeliveryRepository extends JpaRepository<ConnectorDelivery, Long> {
    Optional<ConnectorDelivery> findBySubscriptionIdAndExternalEventId(Long subscriptionId, String externalEventId);
    Page<ConnectorDelivery> findBySubscriptionIdAndUserIdOrderByReceivedAtDescIdDesc(
            Long subscriptionId, Long userId, Pageable pageable);
}
