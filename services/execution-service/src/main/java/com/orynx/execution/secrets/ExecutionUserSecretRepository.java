package com.orynx.execution.secrets;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface ExecutionUserSecretRepository extends JpaRepository<ExecutionUserSecret, Long> {

    Optional<ExecutionUserSecret> findByUserIdAndSecretKey(Long userId, String secretKey);
}
