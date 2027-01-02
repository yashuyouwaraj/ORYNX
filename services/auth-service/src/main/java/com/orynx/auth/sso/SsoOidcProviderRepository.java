package com.orynx.auth.sso;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface SsoOidcProviderRepository extends JpaRepository<SsoOidcProviderEntity, Long> {
    Optional<SsoOidcProviderEntity> findByOrgKey(String orgKey);
}
