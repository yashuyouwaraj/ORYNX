package com.orynx.orchestrator.webhook;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface WebhookTriggerRepository extends JpaRepository<WebhookTrigger, Long> {

    Optional<WebhookTrigger> findByTriggerKey(String triggerKey);

    Optional<WebhookTrigger> findByIdAndUserId(Long id, Long userId);

    boolean existsByTriggerKey(String triggerKey);

    Page<WebhookTrigger> findByUserId(Long userId, Pageable pageable);

    Page<WebhookTrigger> findByWorkflowIdAndUserId(Long workflowId, Long userId, Pageable pageable);
}
