package com.orynx.orchestrator.connector;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;

public interface ConnectorConnectionRepository extends JpaRepository<ConnectorConnection, Long> {
    List<ConnectorConnection> findByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    List<ConnectorConnection> findByUserIdAndProviderOrderByCreatedAtDescIdDesc(Long userId, ConnectorProviderType provider);
    Optional<ConnectorConnection> findByIdAndUserId(Long id, Long userId);
    Optional<ConnectorConnection> findByUserIdAndProviderAndExternalAccountId(
            Long userId, ConnectorProviderType provider, String externalAccountId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from ConnectorConnection c where c.id = :id")
    Optional<ConnectorConnection> findByIdForUpdate(@Param("id") Long id);
}
