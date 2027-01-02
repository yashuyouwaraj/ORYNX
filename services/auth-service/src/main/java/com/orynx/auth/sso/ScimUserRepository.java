package com.orynx.auth.sso;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface ScimUserRepository extends JpaRepository<ScimUserEntity, Long> {
    Optional<ScimUserEntity> findByScimUserId(String scimUserId);
    Optional<ScimUserEntity> findByOrgKeyAndUserName(String orgKey, String userName);
    List<ScimUserEntity> findByOrgKeyOrderByCreatedAtDescIdDesc(String orgKey);
}
