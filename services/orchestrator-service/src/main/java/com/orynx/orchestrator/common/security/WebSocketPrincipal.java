package com.orynx.orchestrator.common.security;

import java.security.Principal;
import java.time.Instant;

/**
 * Authenticated WebSocket session principal backed by a verified JWT.
 * {@link #getName()} returns the numeric userId string so Spring's user-destination
 * routing (/user/queue/*) isolates deliveries strictly to the authenticated owner.
 */
public class WebSocketPrincipal implements Principal {

    private final Long userId;
    private final String email;
    private final Instant expiresAt;
    private final String jti;
    private final Instant issuedAt;

    public WebSocketPrincipal(Long userId, String email, Instant expiresAt) {
        this(userId, email, expiresAt, null, null);
    }

    public WebSocketPrincipal(Long userId, String email, Instant expiresAt, String jti, Instant issuedAt) {
        this.userId = userId;
        this.email = email;
        this.expiresAt = expiresAt;
        this.jti = jti;
        this.issuedAt = issuedAt;
    }

    @Override
    public String getName() {
        return String.valueOf(userId);
    }

    public Long getUserId() {
        return userId;
    }

    public String getEmail() {
        return email;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public String getJti() {
        return jti;
    }

    public Instant getIssuedAt() {
        return issuedAt;
    }

    public boolean isExpired() {
        return expiresAt != null && Instant.now().isAfter(expiresAt);
    }
}
