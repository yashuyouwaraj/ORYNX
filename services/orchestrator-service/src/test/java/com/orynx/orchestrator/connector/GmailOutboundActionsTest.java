package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GmailOutboundActionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Mock private ConnectorConnectionRepository connectionRepository;
    @Mock private ConnectorSubscriptionRepository subscriptionRepository;
    @Mock private ConnectorDeliveryRepository deliveryRepository;
    @Mock private WorkflowRepository workflowRepository;
    @Mock private ConnectorCredentialService credentialService;
    @Mock private GoogleOAuthService googleOAuthService;
    @Mock private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Mock private HumanWaitRepository humanWaitRepository;

    private GmailConnectorHandler gmailHandler;
    private ConnectorService connectorService;

    @BeforeEach
    void setUp() {
        gmailHandler = new GmailConnectorHandler();
        connectorService = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(gmailHandler)
        );
        connectorService.setHumanWaitRepository(humanWaitRepository);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResp(int status, String body) {
        HttpResponse<String> r = mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(status);
        lenient().when(r.body()).thenReturn(body);
        return r;
    }

    private ConnectorConnection gmailConn(Long userId, String scopesJson) {
        return ConnectorConnection.builder()
                .id(10L)
                .userId(userId)
                .provider(ConnectorProviderType.GMAIL)
                .externalAccountId("test@example.com")
                .displayName("Test Gmail")
                .authType(ConnectorAuthType.OAUTH2)
                .scopes(scopesJson)
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();
    }

    private HumanWait approvedWait(Long userId, Long execId) {
        return HumanWait.builder()
                .id(1L).userId(userId).workflowId(5L).executionId(execId)
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .prompt("Approve email").build();
    }

    @Test
    void sendMessage_multipartWithCcBcc_succeedsAndRedactsToken() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        gmailHandler.setHttpExecutor(req -> {
            assertThat(req.uri().toString()).isEqualTo("https://gmail.googleapis.com/gmail/v1/users/me/messages/send");
            assertThat(req.headers().firstValue("Authorization")).contains("Bearer fake-token-123");
            capturedBody.set(readBody(req));
            return mockResp(200, "{\"id\":\"gm-sent-1\",\"threadId\":\"th-1\",\"labelIds\":[\"SENT\"]}");
        });

        Map<String, Object> result = gmailHandler.sendMessage("fake-token-123", Map.of(
                "to", List.of("alice@example.com"),
                "cc", "bob@example.com",
                "bcc", "audit@example.com",
                "subject", "Quarterly Update",
                "bodyText", "Hello plain",
                "bodyHtml", "<p>Hello HTML</p>"
        ));

        assertThat(result)
                .containsEntry("provider", "GMAIL")
                .containsEntry("operation", "GMAIL_SEND_MESSAGE")
                .containsEntry("messageId", "gm-sent-1")
                .containsEntry("threadId", "th-1")
                .containsEntry("subject", "Quarterly Update");
        assertThat(result.toString()).doesNotContain("fake-token-123");

        Map<?, ?> payload = JSON.readValue(capturedBody.get(), Map.class);
        String mime = new String(Base64.getUrlDecoder().decode((String) payload.get("raw")), StandardCharsets.UTF_8);
        assertThat(mime)
                .contains("To: alice@example.com")
                .contains("Cc: bob@example.com")
                .contains("Bcc: audit@example.com")
                .contains("Subject: Quarterly Update")
                .contains("multipart/alternative")
                .contains("Hello plain")
                .contains("<p>Hello HTML</p>");
    }

    @Test
    void replyToMessage_threadsCorrectlyWithInReplyToAndReferences() throws Exception {
        AtomicReference<String> sentPayload = new AtomicReference<>();
        gmailHandler.setHttpExecutor(req -> {
            if ("GET".equals(req.method())) {
                return mockResp(200, """
                        {
                          "id": "orig-123",
                          "threadId": "thread-999",
                          "payload": {
                            "headers": [
                              {"name": "From", "value": "Sender Name <sender@example.com>"},
                              {"name": "Reply-To", "value": "replyhere@example.com"},
                              {"name": "Subject", "value": "Support Ticket #42"},
                              {"name": "Message-ID", "value": "<msg-42@mail.example.com>"},
                              {"name": "References", "value": "<msg-41@mail.example.com>"}
                            ]
                          }
                        }
                        """);
            }
            sentPayload.set(readBody(req));
            return mockResp(200, "{\"id\":\"reply-456\",\"threadId\":\"thread-999\",\"labelIds\":[\"SENT\"]}");
        });

        Map<String, Object> result = gmailHandler.replyToMessage("tok", Map.of(
                "messageId", "orig-123",
                "bodyText", "Thanks for reaching out!"
        ));

        assertThat(result)
                .containsEntry("operation", "GMAIL_REPLY_MESSAGE")
                .containsEntry("messageId", "reply-456")
                .containsEntry("inReplyToMessageId", "orig-123")
                .containsEntry("threadId", "thread-999")
                .containsEntry("subject", "Re: Support Ticket #42")
                .containsEntry("to", List.of("replyhere@example.com"));

        Map<?, ?> payload = JSON.readValue(sentPayload.get(), Map.class);
        assertThat(payload.get("threadId")).isEqualTo("thread-999");
        String mime = new String(Base64.getUrlDecoder().decode((String) payload.get("raw")), StandardCharsets.UTF_8);
        assertThat(mime)
                .contains("In-Reply-To: <msg-42@mail.example.com>")
                .contains("References: <msg-41@mail.example.com> <msg-42@mail.example.com>")
                .contains("Subject: Re: Support Ticket #42");
    }

    @Test
    void replyToMessage_refusesWhenOriginalHasNoThreadId() {
        gmailHandler.setHttpExecutor(req -> mockResp(200, "{\"id\":\"orig-123\"}"));

        assertThatThrownBy(() -> gmailHandler.replyToMessage("tok", Map.of(
                "messageId", "orig-123",
                "bodyText", "Reply body"
        )))
                .isInstanceOf(ConnectorValidationException.class)
                .hasMessageContaining("threadId");
    }

    @Test
    void sendMessage_rejectsInvalidEmailCrlfAndMissingFields() {
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of(
                "to", "not-an-email", "subject", "Hi", "bodyText", "x"
        ))).isInstanceOf(ConnectorValidationException.class);

        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of(
                "to", "a@example.com", "subject", "Hi\r\nBcc: evil@example.com", "bodyText", "x"
        ))).isInstanceOf(ConnectorValidationException.class);

        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of(
                "to", "a@example.com", "subject", "Hi"
        ))).isInstanceOf(ConnectorValidationException.class);
    }

    @Test
    void gmailErrorClassification_handles401_403_404_400_429_503() {
        gmailHandler.setHttpExecutor(req -> mockResp(401, "{}"));
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of("to", "a@b.com", "subject", "s", "bodyText", "b")))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("401");

        gmailHandler.setHttpExecutor(req -> mockResp(403, "{}"));
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of("to", "a@b.com", "subject", "s", "bodyText", "b")))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("403");

        gmailHandler.setHttpExecutor(req -> mockResp(404, "{}"));
        assertThatThrownBy(() -> gmailHandler.replyToMessage("tok", Map.of("messageId", "missing1", "bodyText", "b")))
                .isInstanceOf(ConnectorNotFoundException.class);

        gmailHandler.setHttpExecutor(req -> mockResp(400, "{}"));
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of("to", "a@b.com", "subject", "s", "bodyText", "b")))
                .isInstanceOf(ConnectorValidationException.class);

        gmailHandler.setHttpExecutor(req -> mockResp(429, "{}"));
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of("to", "a@b.com", "subject", "s", "bodyText", "b")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("429");

        gmailHandler.setHttpExecutor(req -> mockResp(503, "{}"));
        assertThatThrownBy(() -> gmailHandler.sendMessage("tok", Map.of("to", "a@b.com", "subject", "s", "bodyText", "b")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("503");
    }

    @Test
    void executeGoogleOperation_enforcesScopeAndHumanApproval() {
        ConnectorConnection readOnlyConn = gmailConn(7L, "[\"https://www.googleapis.com/auth/gmail.readonly\"]");
        when(connectionRepository.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(readOnlyConn));

        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 10L, "GMAIL_SEND_MESSAGE",
                Map.of("to", "a@b.com", "subject", "s", "bodyText", "b"), 99L))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("gmail.send");

        ConnectorConnection sendConn = gmailConn(7L, "[\"https://www.googleapis.com/auth/gmail.send\"]");
        when(connectionRepository.findByIdAndUserId(10L, 7L)).thenReturn(Optional.of(sendConn));

        // Missing executionId -> refused
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 10L, "GMAIL_SEND_MESSAGE",
                Map.of("to", "a@b.com", "subject", "s", "bodyText", "b"), null))
                .isInstanceOf(ConnectorConflictException.class);

        // No APPROVED HumanWait (pending/rejected) -> refused
        when(humanWaitRepository.findByExecutionIdAndStatus(99L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of());
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 10L, "GMAIL_REPLY_MESSAGE",
                Map.of("messageId", "orig-1", "bodyText", "b"), 99L))
                .isInstanceOf(ConnectorConflictException.class);

        // Wrong-owner approval -> refused
        when(humanWaitRepository.findByExecutionIdAndStatus(99L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(approvedWait(888L, 99L)));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 10L, "GMAIL_SEND_MESSAGE",
                Map.of("to", "a@b.com", "subject", "s", "bodyText", "b"), 99L))
                .isInstanceOf(ConnectorConflictException.class);

        // Owner-approved -> allowed & sends (bound action hash + atomic consume)
        Map<String, Object> approvedParams = Map.of("to", "a@b.com", "subject", "Approved", "bodyText", "Go");
        String hash = ConnectorService.computeActionHash("GMAIL_SEND_MESSAGE", 10L, approvedParams);
        when(humanWaitRepository.findByExecutionIdAndStatus(99L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(1L).userId(7L).workflowId(5L).executionId(99L)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson("{\"approvedOperation\":\"GMAIL_SEND_MESSAGE\",\"approvedActionHash\":\"" + hash + "\"}")
                        .version(0L)
                        .prompt("Approve email").build()));
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(googleOAuthService.getValidAccessToken(sendConn)).thenReturn("valid-tok");
        gmailHandler.setHttpExecutor(req -> mockResp(200, "{\"id\":\"sent-ok\",\"threadId\":\"th-ok\"}"));

        Map<String, Object> out = connectorService.executeGoogleOperation(
                7L, 10L, "GMAIL_SEND_MESSAGE", approvedParams, 99L);
        assertThat(out).containsEntry("messageId", "sent-ok").containsEntry("threadId", "th-ok");
    }

    private static String readBody(HttpRequest req) {
        StringBuilder sb = new StringBuilder();
        req.bodyPublisher().ifPresent(pub -> pub.subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            @Override public void onSubscribe(java.util.concurrent.Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            @Override public void onNext(java.nio.ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                sb.append(new String(b, StandardCharsets.UTF_8));
            }
            @Override public void onError(Throwable t) {}
            @Override public void onComplete() {}
        }));
        return sb.toString();
    }
}
