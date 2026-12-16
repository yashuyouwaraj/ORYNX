package com.orynx.orchestrator.connector;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ConnectorSubscriptionRepository extends JpaRepository<ConnectorSubscription, Long> {
    List<ConnectorSubscription> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    List<ConnectorSubscription> findByUserIdAndProviderOrderByCreatedAtDescIdDesc(Long userId, ConnectorProviderType provider);
    List<ConnectorSubscription> findByUserIdAndWorkflowIdOrderByCreatedAtDescIdDesc(Long userId, Long workflowId);
    List<ConnectorSubscription> findByUserIdAndConnectionIdOrderByCreatedAtDescIdDesc(Long userId, Long connectionId);
    Optional<ConnectorSubscription> findByIdAndUserId(Long id, Long userId);
    Optional<ConnectorSubscription> findBySubscriptionKey(String subscriptionKey);
    void deleteByConnectionIdAndUserId(Long connectionId, Long userId);
}
