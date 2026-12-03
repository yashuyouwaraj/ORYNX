package com.orynx.realtime.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active WebSocket sessions, their authenticated {@link WebSocketPrincipal},
 * and the validated session Bearer token (in-memory only, never logged or serialized)
 * so outbound delivery can enforce JWT expiry/revocation and SUBSCRIBE can delegate
 * workflow ownership checks to orchestrator-service.
 */
@Component
@Slf4j
public class WebSocketSessionRegistry {

    private final ConcurrentHashMap<String, WebSocketPrincipal> principalsBySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> bearerTokensBySessionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WebSocketSession> transportSessionsBySessionId = new ConcurrentHashMap<>();

    public void registerPrincipal(String sessionId, WebSocketPrincipal principal, String bearerToken) {
        if (sessionId != null && !sessionId.isBlank() && principal != null) {
            principalsBySessionId.put(sessionId, principal);
            if (bearerToken != null && !bearerToken.isBlank()) {
                bearerTokensBySessionId.put(sessionId, bearerToken);
            }
        }
    }

    public void registerTransportSession(WebSocketSession session) {
        if (session != null && session.getId() != null) {
            transportSessionsBySessionId.put(session.getId(), session);
        }
    }

    public WebSocketPrincipal getPrincipal(String sessionId) {
        return sessionId != null ? principalsBySessionId.get(sessionId) : null;
    }

    public String getBearerToken(String sessionId) {
        return sessionId != null ? bearerTokensBySessionId.get(sessionId) : null;
    }

    public void terminateSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        principalsBySessionId.remove(sessionId);
        bearerTokensBySessionId.remove(sessionId);
        WebSocketSession session = transportSessionsBySessionId.remove(sessionId);
        if (session != null && session.isOpen()) {
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (IOException ex) {
                log.debug("Failed to close WebSocket session {}: {}", sessionId, ex.getMessage());
            }
        }
    }

    public void removeSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        principalsBySessionId.remove(sessionId);
        bearerTokensBySessionId.remove(sessionId);
        transportSessionsBySessionId.remove(sessionId);
    }
}
