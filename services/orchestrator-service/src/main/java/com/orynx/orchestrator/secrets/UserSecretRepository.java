package com.orynx.orchestrator.secrets;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface UserSecretRepository extends JpaRepository<UserSecret, Long> {

    List<UserSecret> findByUserIdOrderBySecretKeyAsc(Long userId);

    List<UserSecret> findByOrgIdOrderBySecretKeyAsc(Long orgId);

    Optional<UserSecret> findByUserIdAndSecretKey(Long userId, String secretKey);

    Optional<UserSecret> findByIdAndUserId(Long id, Long userId);

    boolean existsByUserIdAndSecretKey(Long userId, String secretKey);
}
