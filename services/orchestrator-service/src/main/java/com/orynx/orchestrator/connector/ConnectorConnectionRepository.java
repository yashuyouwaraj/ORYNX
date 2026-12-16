package com.orynx.orchestrator.connector;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ConnectorConnectionRepository extends JpaRepository<ConnectorConnection, Long> {
    List<ConnectorConnection> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    List<ConnectorConnection> findByUserIdAndProviderOrderByCreatedAtDescIdDesc(Long userId, ConnectorProviderType provider);
    Optional<ConnectorConnection> findByIdAndUserId(Long id, Long userId);
    Optional<ConnectorConnection> findByUserIdAndProviderAndExternalAccountId(
            Long userId, ConnectorProviderType provider, String externalAccountId);
}
