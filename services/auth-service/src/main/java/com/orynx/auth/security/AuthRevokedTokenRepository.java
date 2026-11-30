package com.orynx.auth.security;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface AuthRevokedTokenRepository extends JpaRepository<AuthRevokedToken, String> {

    boolean existsByJtiAndExpiresAtAfter(String jti, Instant now);

    List<AuthRevokedToken> findByExpiresAtAfter(Instant now);

    @Modifying
    @Query("DELETE FROM AuthRevokedToken t WHERE t.expiresAt <= :now")
    int deleteExpired(@Param("now") Instant now);
}
