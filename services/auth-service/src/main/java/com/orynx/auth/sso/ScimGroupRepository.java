package com.orynx.auth.sso;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface ScimGroupRepository extends JpaRepository<ScimGroupEntity, Long> {
    Optional<ScimGroupEntity> findByOrgKeyAndExternalId(String orgKey, String externalId);
}
