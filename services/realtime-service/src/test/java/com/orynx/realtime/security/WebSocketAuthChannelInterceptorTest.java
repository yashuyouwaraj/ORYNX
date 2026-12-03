package com.orynx.realtime.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketAuthChannelInterceptorTest {

    private static RSAPrivateKey privateKey;
    private static RSAPublicKey publicKey;
    private static final String KID = "test-key-1";

    private RealtimeJwtService jwtService;
    private RealtimeRedisRevocationService revocationService;
    private WorkflowOwnershipVerifier ownershipVerifier;
    private WebSocketSessionRegistry sessionRegistry;
    private WebSocketAuthChannelInterceptor inboundInterceptor;
    private WebSocketOutboundAuthChannelInterceptor outboundInterceptor;
    private MessageChannel channel;

    @BeforeAll
    static void generateKeys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        privateKey = (RSAPrivateKey) kp.getPrivate();
        publicKey = (RSAPublicKey) kp.getPublic();
    }

    @BeforeEach
    void setUp() {
        RealtimeJwksKeyResolver keyResolver = new RealtimeJwksKeyResolver(
                null, "localhost", 300, 10, null, KID, null
        );
        keyResolver.registerStaticKey(KID, publicKey);

        revocationService = mock(RealtimeRedisRevocationService.class);
        when(revocationService.checkRevocation(any(), any(), any()))
                .thenReturn(RealtimeRedisRevocationService.Status.VALID);

        jwtService = new RealtimeJwtService(keyResolver, revocationService);
        ownershipVerifier = mock(WorkflowOwnershipVerifier.class);
        sessionRegistry = new WebSocketSessionRegistry();
        inboundInterceptor = new WebSocketAuthChannelInterceptor(
                jwtService, ownershipVerifier, sessionRegistry, revocationService
        );
        outboundInterceptor = new WebSocketOutboundAuthChannelInterceptor(sessionRegistry, revocationService);
        channel = mock(MessageChannel.class);
    }

    private String issueToken(Long userId, String jti, Instant issuedAt, Instant expiresAt) {
        return Jwts.builder()
                .setHeaderParam("kid", KID)
                .setSubject("user" + userId + "@orynx.test")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setId(jti)
                .claim("userId", userId)
                .setIssuedAt(Date.from(issuedAt))
                .setExpiration(Date.from(expiresAt))
                .signWith(privateKey, SignatureAlgorithm.RS256)
                .compact();
    }

    private Message<byte[]> stompFrame(StompCommand command, String sessionId, String destination, String authHeader, WebSocketPrincipal principal) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId(sessionId);
        if (destination != null) {
            accessor.setDestination(destination);
        }
        if (authHeader != null) {
            accessor.addNativeHeader("Authorization", authHeader);
        }
        if (principal != null) {
            accessor.setUser(principal);
        }
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    @Test
    void connectWithValidRs256JwtSetsPrincipalAndTracksSession() {
        String token = issueToken(42L, "jti-1", Instant.now().minusSeconds(10), Instant.now().plusSeconds(300));
        Message<byte[]> frame = stompFrame(StompCommand.CONNECT, "sess-1", null, "Bearer " + token, null);

        Message<?> result = inboundInterceptor.preSend(frame, channel);
        assertNotNull(result);

        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(result);
        assertInstanceOf(WebSocketPrincipal.class, accessor.getUser());
        WebSocketPrincipal principal = (WebSocketPrincipal) accessor.getUser();
        assertEquals(42L, principal.getUserId());
        assertEquals("42", principal.getName());
        assertEquals(token, sessionRegistry.getBearerToken("sess-1"));
    }

    @Test
    void connectRejectsMissingExpiredAndRevokedTokens() {
        Message<byte[]> missing = stompFrame(StompCommand.CONNECT, "sess-m", null, null, null);
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(missing, channel));

        String expiredToken = issueToken(42L, "jti-exp", Instant.now().minusSeconds(600), Instant.now().minusSeconds(60));
        Message<byte[]> expired = stompFrame(StompCommand.CONNECT, "sess-e", null, "Bearer " + expiredToken, null);
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(expired, channel));

        String revokedToken = issueToken(42L, "jti-rev", Instant.now().minusSeconds(10), Instant.now().plusSeconds(300));
        when(revocationService.checkRevocation(eq("jti-rev"), eq(42L), any()))
                .thenReturn(RealtimeRedisRevocationService.Status.REVOKED);
        Message<byte[]> revoked = stompFrame(StompCommand.CONNECT, "sess-r", null, "Bearer " + revokedToken, null);
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(revoked, channel));
    }

    @Test
    void subscribeAllowsUserQueuesAndOwnedWorkflowTopicsAndRejectsCrossTenantAndGlobalTopics() {
        String token = issueToken(7L, "jti-7", Instant.now().minusSeconds(5), Instant.now().plusSeconds(300));
        WebSocketPrincipal principal = new WebSocketPrincipal(7L, "u7@orynx.test", Instant.now().plusSeconds(300), "jti-7", Instant.now().minusSeconds(5));
        sessionRegistry.registerPrincipal("sess-7", principal, token);

        // User-scoped queues allowed
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/user/queue/workflows", null, principal), channel));
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/user/queue/tasks", null, principal), channel));
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/user/queue/agent-messages", null, principal), channel));

        // Owned workflow topics allowed
        when(ownershipVerifier.ownsWorkflow(101L, 7L, token)).thenReturn(true);
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows/101", null, principal), channel));
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows/101/tasks", null, principal), channel));
        assertNotNull(inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows/101/agent-messages", null, principal), channel));

        // Non-owned workflow rejected
        when(ownershipVerifier.ownsWorkflow(202L, 7L, token)).thenReturn(false);
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows/202", null, principal), channel));
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows/202/agent-messages", null, principal), channel));

        // Global broadcast topics rejected
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/workflows", null, principal), channel));
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/tasks", null, principal), channel));
        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SUBSCRIBE, "sess-7", "/topic/agent-messages", null, principal), channel));
    }

    @Test
    void clientSendIsUnconditionallyRejectedAndDisconnectCleansUpSession() {
        WebSocketPrincipal principal = new WebSocketPrincipal(9L, "u9@orynx.test", Instant.now().plusSeconds(300), "jti-9", Instant.now());
        sessionRegistry.registerPrincipal("sess-9", principal, "tok-9");

        assertThrows(MessageDeliveryException.class, () -> inboundInterceptor.preSend(
                stompFrame(StompCommand.SEND, "sess-9", "/app/anything", null, principal), channel));

        inboundInterceptor.preSend(stompFrame(StompCommand.DISCONNECT, "sess-9", null, null, principal), channel);
        assertNull(sessionRegistry.getPrincipal("sess-9"));
        assertNull(sessionRegistry.getBearerToken("sess-9"));
    }

    @Test
    void outboundInterceptorSuppressesAndTerminatesRevokedOrExpiredSessions() throws Exception {
        WebSocketSession transport = mock(WebSocketSession.class);
        when(transport.getId()).thenReturn("sess-out");
        when(transport.isOpen()).thenReturn(true);
        sessionRegistry.registerTransportSession(transport);

        WebSocketPrincipal validPrincipal = new WebSocketPrincipal(
                11L, "u11@orynx.test", Instant.now().plusSeconds(300), "jti-11", Instant.now());
        sessionRegistry.registerPrincipal("sess-out", validPrincipal, "tok-11");

        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setSessionId("sess-out");
        accessor.setUser(validPrincipal);
        Message<String> outboundMsg = MessageBuilder.createMessage("{}", accessor.getMessageHeaders());

        // Active session passes
        assertNotNull(outboundInterceptor.preSend(outboundMsg, channel));

        // Revoke token -> outbound frame suppressed and transport session closed
        when(revocationService.checkRevocation(eq("jti-11"), eq(11L), any()))
                .thenReturn(RealtimeRedisRevocationService.Status.REVOKED);

        assertNull(outboundInterceptor.preSend(outboundMsg, channel));
        verify(transport).close(CloseStatus.POLICY_VIOLATION);
        assertNull(sessionRegistry.getPrincipal("sess-out"));
    }
}
