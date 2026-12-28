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

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SlackOutboundActionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Mock private ConnectorConnectionRepository connectionRepository;
    @Mock private ConnectorSubscriptionRepository subscriptionRepository;
    @Mock private ConnectorDeliveryRepository deliveryRepository;
    @Mock private WorkflowRepository workflowRepository;
    @Mock private ConnectorCredentialService credentialService;
    @Mock private GoogleOAuthService googleOAuthService;
    @Mock private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Mock private HumanWaitRepository humanWaitRepository;

    private SlackConnectorHandler slackHandler;
    private ConnectorService connectorService;

    @BeforeEach
    void setUp() {
        slackHandler = new SlackConnectorHandler();
        connectorService = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(slackHandler)
        );
        connectorService.setHumanWaitRepository(humanWaitRepository);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResp(int status, String body, Map<String, List<String>> hdrs) {
        HttpResponse<String> r = mock(HttpResponse.class);
        lenient().when(r.statusCode()).thenReturn(status);
        lenient().when(r.body()).thenReturn(body);
        lenient().when(r.headers()).thenReturn(HttpHeaders.of(hdrs, (k, v) -> true));
        return r;
    }

    private HttpResponse<String> mockResp(int status, String body) {
        return mockResp(status, body, Map.of());
    }

    private ConnectorConnection slackConn(Long userId, String scopesJson, ConnectorConnectionStatus status) {
        return ConnectorConnection.builder()
                .id(20L).userId(userId).provider(ConnectorProviderType.SLACK)
                .externalAccountId("T01234567").displayName("Test Slack")
                .authType(ConnectorAuthType.BOT_TOKEN).scopes(scopesJson)
                .status(status).build();
    }

    private HumanWait approvedWait(Long userId, Long execId) {
        return HumanWait.builder()
                .id(2L).userId(userId).workflowId(5L).executionId(execId)
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .prompt("Approve Slack message").build();
    }

    @Test
    void postReplyUpdateAndReaction_succeedAndRedactToken() throws Exception {
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        slackHandler.setHttpExecutor(req -> {
            capturedUrl.set(req.uri().toString());
            capturedBody.set(readBody(req));
            if (req.uri().toString().endsWith("/reactions.add")) {
                return mockResp(200, "{\"ok\":true}");
            }
            return mockResp(200, "{\"ok\":true,\"channel\":\"C01234567\",\"ts\":\"1700000000.123456\"}");
        });

        Map<String, Object> posted = slackHandler.postMessage("xoxb-secret-token", Map.of(
                "channel", "C01234567",
                "text", "Deploy complete",
                "blocks", List.of(Map.of("type", "section", "text", Map.of("type", "mrkdwn", "text", "*Deploy*"))),
                "replyBroadcast", true
        ));
        assertThat(posted).containsEntry("operation", "SLACK_POST_MESSAGE").containsEntry("ts", "1700000000.123456");
        assertThat(posted.toString()).doesNotContain("xoxb-secret-token");
        assertThat(capturedUrl.get()).endsWith("/chat.postMessage");
        assertThat(JSON.readValue(capturedBody.get(), Map.class)).containsEntry("reply_broadcast", true);

        Map<String, Object> replied = slackHandler.replyMessage("xoxb-secret-token", Map.of(
                "channel", "C01234567", "threadTs", "1700000000.123456", "text", "Thread reply"
        ));
        assertThat(replied).containsEntry("operation", "SLACK_REPLY_MESSAGE").containsEntry("threadTs", "1700000000.123456");
        assertThat(JSON.readValue(capturedBody.get(), Map.class)).containsEntry("thread_ts", "1700000000.123456");

        Map<String, Object> updated = slackHandler.updateMessage("xoxb-secret-token", Map.of(
                "channel", "C01234567", "ts", "1700000000.123456", "text", "Updated text"
        ));
        assertThat(updated).containsEntry("operation", "SLACK_UPDATE_MESSAGE");
        assertThat(capturedUrl.get()).endsWith("/chat.update");

        Map<String, Object> reacted = slackHandler.addReaction("xoxb-secret-token", Map.of(
                "channel", "C01234567", "ts", "1700000000.123456", "emoji", ":white_check_mark:"
        ));
        assertThat(reacted).containsEntry("operation", "SLACK_ADD_REACTION")
                .containsEntry("emoji", "white_check_mark")
                .containsEntry("alreadyReacted", false);
    }

    @Test
    void addReaction_alreadyReacted_isIdempotent() {
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":false,\"error\":\"already_reacted\"}"));
        Map<String, Object> res = slackHandler.addReaction("tok", Map.of(
                "channel", "C01234567", "ts", "1700000000.123456", "emoji", "thumbsup"
        ));
        assertThat(res).containsEntry("alreadyReacted", true);
    }

    @Test
    void rejectsInvalidChannelTimestampEmojiAndMissingFields() {
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "bad!", "text", "hi")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> slackHandler.replyMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> slackHandler.updateMessage("tok", Map.of("channel", "C01234567", "ts", "not-a-ts", "text", "hi")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> slackHandler.addReaction("tok", Map.of("channel", "C01234567", "ts", "1700000000.123456", "emoji", "bad emoji!")))
                .isInstanceOf(ConnectorValidationException.class);
    }

    @Test
    void classifiesSlackErrorsAndRateLimits() {
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":false,\"error\":\"token_revoked\"}"));
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("token_revoked");

        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":false,\"error\":\"missing_scope\"}"));
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("missing_scope");

        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":false,\"error\":\"channel_not_found\"}"));
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(ConnectorNotFoundException.class).hasMessageContaining("channel_not_found");

        slackHandler.setHttpExecutor(req -> mockResp(429, "{}", Map.of("Retry-After", List.of("12"))));
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("Retry-After=12");

        slackHandler.setHttpExecutor(req -> mockResp(503, "{}"));
        assertThatThrownBy(() -> slackHandler.postMessage("tok", Map.of("channel", "C01234567", "text", "hi")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("503");
    }

    @Test
    void connectorService_enforcesSlackScopeStatusAndHumanApproval() {
        ConnectorConnection missingScope = slackConn(7L, "[\"channels:read\"]", ConnectorConnectionStatus.ACTIVE);
        when(connectionRepository.findByIdAndUserId(20L, 7L)).thenReturn(Optional.of(missingScope));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 20L, "SLACK_POST_MESSAGE", Map.of("channel", "C01234567", "text", "hi"), 88L))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("chat:write");

        ConnectorConnection revokedConn = slackConn(7L, "[\"chat:write\"]", ConnectorConnectionStatus.ERROR);
        when(connectionRepository.findByIdAndUserId(20L, 7L)).thenReturn(Optional.of(revokedConn));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 20L, "SLACK_POST_MESSAGE", Map.of("channel", "C01234567", "text", "hi"), 88L))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("not active");

        ConnectorConnection activeConn = slackConn(7L, "[\"chat:write\",\"reactions:write\"]", ConnectorConnectionStatus.ACTIVE);
        when(connectionRepository.findByIdAndUserId(20L, 7L)).thenReturn(Optional.of(activeConn));

        // Missing approval (pending/rejected) -> refused
        when(humanWaitRepository.findByExecutionIdAndStatus(88L, HumanWaitStatus.APPROVED)).thenReturn(List.of());
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 20L, "SLACK_REPLY_MESSAGE",
                Map.of("channel", "C01234567", "threadTs", "1700000000.123456", "text", "hi"), 88L))
                .isInstanceOf(ConnectorConflictException.class);

        // Wrong owner approval -> refused
        when(humanWaitRepository.findByExecutionIdAndStatus(88L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(approvedWait(999L, 88L)));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 20L, "SLACK_POST_MESSAGE", Map.of("channel", "C01234567", "text", "hi"), 88L))
                .isInstanceOf(ConnectorConflictException.class);

        // Owner approved -> succeeds (bound action hash + atomic consume)
        Map<String, Object> approvedParams = Map.of("channel", "C01234567", "text", "Approved!");
        String hash = ConnectorService.computeActionHash("SLACK_POST_MESSAGE", 20L, approvedParams);
        when(humanWaitRepository.findByExecutionIdAndStatus(88L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(2L).userId(7L).workflowId(5L).executionId(88L)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson("{\"approvedOperation\":\"SLACK_POST_MESSAGE\",\"approvedActionHash\":\"" + hash + "\"}")
                        .version(0L)
                        .prompt("Approve Slack message").build()));
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(credentialService.decryptCredentials(activeConn)).thenReturn(Map.of("botToken", "xoxb-real"));
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":true,\"channel\":\"C01234567\",\"ts\":\"1700000001.000100\"}"));

        Map<String, Object> out = connectorService.executeGoogleOperation(
                7L, 20L, "SLACK_POST_MESSAGE", approvedParams, 88L);
        assertThat(out).containsEntry("ts", "1700000001.000100");
        assertThat(out.toString()).doesNotContain("xoxb-real");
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
