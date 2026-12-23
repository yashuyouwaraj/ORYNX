package com.orynx.orchestrator.httptrigger;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface HttpSyncTriggerRepository extends JpaRepository<HttpSyncTrigger, Long> {
    Optional<HttpSyncTrigger> findByTriggerKey(String triggerKey);
    Optional<HttpSyncTrigger> findByIdAndUserId(Long id, Long userId);
    Page<HttpSyncTrigger> findByUserId(Long userId, Pageable pageable);
    Page<HttpSyncTrigger> findByWorkflowIdAndUserId(Long workflowId, Long userId, Pageable pageable);
    boolean existsByTriggerKey(String triggerKey);
}
