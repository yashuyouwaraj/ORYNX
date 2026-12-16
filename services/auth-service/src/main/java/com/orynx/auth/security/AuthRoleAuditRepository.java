package com.orynx.auth.security;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AuthRoleAuditRepository extends JpaRepository<AuthRoleAudit, Long> {
    List<AuthRoleAudit> findByTargetUserIdOrderByCreatedAtAsc(Long targetUserId);
    List<AuthRoleAudit> findTop50ByOrderByCreatedAtDesc();
}
