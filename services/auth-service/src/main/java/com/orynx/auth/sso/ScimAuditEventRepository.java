package com.orynx.auth.sso;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ScimAuditEventRepository extends JpaRepository<ScimAuditEventEntity, Long> {}
