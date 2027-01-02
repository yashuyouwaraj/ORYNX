package com.orynx.auth.sso;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface ScimTokenRepository extends JpaRepository<ScimTokenEntity, Long> {
    Optional<ScimTokenEntity> findByTokenHashAndActiveTrue(String tokenHash);
    Optional<ScimTokenEntity> findByTokenHash(String tokenHash);
}
