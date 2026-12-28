package com.orynx.orchestrator.enterprise.persistence;

import com.orynx.orchestrator.enterprise.EnterpriseDtos.MembershipStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface EnterpriseMembershipRepository extends JpaRepository<EnterpriseMembershipEntity, Long> {
    Optional<EnterpriseMembershipEntity> findByOrgRefIdAndUserId(Long orgRefId, Long userId);
    List<EnterpriseMembershipEntity> findByOrgRefIdOrderByCreatedAtAsc(Long orgRefId);
    List<EnterpriseMembershipEntity> findByUserIdAndStatus(Long userId, MembershipStatus status);
}
