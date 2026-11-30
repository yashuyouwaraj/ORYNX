package com.orynx.orchestrator.common.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

/**
 * Enforces JWT expiration and distributed Redis revocation on outbound STOMP MESSAGE frames
 * per recipient session.
 */
@Component
@Slf4j
public class WebSocketOutboundAuthChannelInterceptor implements ChannelInterceptor {

    private final WebSocketSessionRegistry sessionRegistry;
    private final OrchestratorRedisRevocationService revocationService;

    public WebSocketOutboundAuthChannelInterceptor(WebSocketSessionRegistry sessionRegistry) {
        this(sessionRegistry, null);
    }

    @Autowired
    public WebSocketOutboundAuthChannelInterceptor(
            WebSocketSessionRegistry sessionRegistry,
            @Autowired(required = false) OrchestratorRedisRevocationService revocationService
    ) {
        this.sessionRegistry = sessionRegistry;
        this.revocationService = revocationService;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        SimpMessageHeaderAccessor accessor =
                MessageHeaderAccessor.getAccessor(message, SimpMessageHeaderAccessor.class);
        if (accessor == null || accessor.getMessageType() != SimpMessageType.MESSAGE) {
            return message;
        }

        String sessionId = accessor.getSessionId();
        WebSocketPrincipal principal = sessionId != null
                ? sessionRegistry.getPrincipal(sessionId)
                : null;

        if (principal == null && accessor.getUser() instanceof WebSocketPrincipal headerPrincipal) {
            principal = headerPrincipal;
        }

        boolean revokedOrUnavailable = principal != null && revocationService != null
                && revocationService.checkRevocation(principal.getJti(), principal.getUserId(), principal.getIssuedAt())
                != OrchestratorRedisRevocationService.Status.VALID;

        if (principal == null || principal.isExpired() || revokedOrUnavailable) {
            log.info("Suppressing outbound WebSocket MESSAGE for expired/revoked/unauthenticated session={}", sessionId);
            if (sessionId != null) {
                sessionRegistry.terminateSession(sessionId);
            }
            return null;
        }

        return message;
    }
}
