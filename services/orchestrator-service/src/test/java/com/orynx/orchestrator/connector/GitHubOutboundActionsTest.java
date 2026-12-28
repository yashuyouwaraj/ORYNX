package com.orynx.orchestrator.connector;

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
import java.net.http.HttpResponse;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GitHubOutboundActionsTest {

    @Mock private ConnectorConnectionRepository connectionRepository;
    @Mock private ConnectorSubscriptionRepository subscriptionRepository;
    @Mock private ConnectorDeliveryRepository deliveryRepository;
    @Mock private WorkflowRepository workflowRepository;
    @Mock private ConnectorCredentialService credentialService;
    @Mock private GoogleOAuthService googleOAuthService;
    @Mock private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Mock private HumanWaitRepository humanWaitRepository;

    private GitHubConnectorHandler githubHandler;
    private ConnectorService connectorService;

    @BeforeEach
    void setUp() {
        githubHandler = new GitHubConnectorHandler();
        connectorService = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(githubHandler)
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

    private ConnectorConnection githubConn(Long userId, ConnectorConnectionStatus status) {
        return ConnectorConnection.builder()
                .id(30L).userId(userId).provider(ConnectorProviderType.GITHUB)
                .externalAccountId("orynx-org").displayName("GitHub Org")
                .authType(ConnectorAuthType.GITHUB_APP).scopes("[\"repo\"]")
                .status(status).build();
    }

    private HumanWait approvedWait(Long userId, Long execId) {
        return HumanWait.builder()
                .id(3L).userId(userId).workflowId(5L).executionId(execId)
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .prompt("Approve GitHub write").build();
    }

    @Test
    void allFourActions_succeedAndRedactToken() {
        githubHandler.setHttpExecutor(req -> {
            String path = req.uri().getPath();
            if (path.endsWith("/issues")) {
                return mockResp(201, "{\"id\":1001,\"number\":42,\"state\":\"open\",\"html_url\":\"https://github.com/o/r/issues/42\"}");
            }
            if (path.endsWith("/comments")) {
                return mockResp(201, "{\"id\":2002,\"html_url\":\"https://github.com/o/r/issues/42#issuecomment-2002\"}");
            }
            if (path.endsWith("/labels")) {
                return mockResp(200, "[{\"name\":\"bug\"},{\"name\":\"triage\"}]");
            }
            return mockResp(200, "{\"id\":3003,\"state\":\"APPROVED\",\"html_url\":\"https://github.com/o/r/pull/9#pullrequestreview-3003\"}");
        });

        Map<String, Object> issue = githubHandler.createIssue("ghp_secret", Map.of(
                "owner", "o", "repo", "r", "title", "Bug report",
                "body", "Details", "labels", List.of("bug"), "assignees", List.of("dev1")
        ));
        assertThat(issue).containsEntry("issueNumber", 42).containsEntry("issueId", 1001)
                .containsEntry("htmlUrl", "https://github.com/o/r/issues/42");
        assertThat(issue.toString()).doesNotContain("ghp_secret");

        Map<String, Object> comment = githubHandler.commentIssue("ghp_secret", Map.of(
                "owner", "o", "repo", "r", "issueNumber", 42, "body", "Looking into this"
        ));
        assertThat(comment).containsEntry("commentId", 2002);

        Map<String, Object> labels = githubHandler.addLabels("ghp_secret", Map.of(
                "owner", "o", "repo", "r", "issueNumber", 42, "labels", "bug,triage"
        ));
        assertThat(labels).containsEntry("labels", List.of("bug", "triage"));

        Map<String, Object> review = githubHandler.createPullRequestReview("ghp_secret", Map.of(
                "owner", "o", "repo", "r", "pullNumber", 9, "event", "APPROVE", "body", "LGTM"
        ));
        assertThat(review).containsEntry("reviewId", 3003).containsEntry("state", "APPROVED");
    }

    @Test
    void rejectsInvalidInputs() {
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "..", "repo", "r", "title", "t")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> githubHandler.commentIssue("tok", Map.of("owner", "o", "repo", "r", "issueNumber", 0, "body", "b")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> githubHandler.addLabels("tok", Map.of("owner", "o", "repo", "r", "issueNumber", 1, "labels", List.of())))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> githubHandler.createPullRequestReview("tok", Map.of("owner", "o", "repo", "r", "pullNumber", 1, "event", "MERGE")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> githubHandler.createPullRequestReview("tok", Map.of("owner", "o", "repo", "r", "pullNumber", 1, "event", "REQUEST_CHANGES")))
                .isInstanceOf(ConnectorValidationException.class);
    }

    @Test
    void classifiesRateLimitsAndAuthErrors() {
        githubHandler.setHttpExecutor(req -> mockResp(401, "{}"));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        // 403 permission error (not rate limited)
        githubHandler.setHttpExecutor(req -> mockResp(403, "{\"message\":\"Resource not accessible\"}"));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("permissions");

        // 403 primary rate limit
        githubHandler.setHttpExecutor(req -> mockResp(403, "{}", Map.of("X-RateLimit-Remaining", List.of("0"), "Retry-After", List.of("60"))));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("Retry-After=60");

        // 403 secondary rate limit
        githubHandler.setHttpExecutor(req -> mockResp(403, "{\"message\":\"You have exceeded a secondary rate limit\"}"));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("rate limited");

        githubHandler.setHttpExecutor(req -> mockResp(429, "{}", Map.of("Retry-After", List.of("30"))));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("Retry-After=30");

        githubHandler.setHttpExecutor(req -> mockResp(404, "{}"));
        assertThatThrownBy(() -> githubHandler.createIssue("tok", Map.of("owner", "o", "repo", "r", "title", "t")))
                .isInstanceOf(ConnectorNotFoundException.class);
    }

    @Test
    void connectorService_enforcesStatusAndHumanApproval() {
        ConnectorConnection inactive = githubConn(7L, ConnectorConnectionStatus.ERROR);
        when(connectionRepository.findByIdAndUserId(30L, 7L)).thenReturn(Optional.of(inactive));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 30L, "GITHUB_CREATE_ISSUE", Map.of("owner", "o", "repo", "r", "title", "t"), 77L))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        ConnectorConnection active = githubConn(7L, ConnectorConnectionStatus.ACTIVE);
        when(connectionRepository.findByIdAndUserId(30L, 7L)).thenReturn(Optional.of(active));

        when(humanWaitRepository.findByExecutionIdAndStatus(77L, HumanWaitStatus.APPROVED)).thenReturn(List.of());
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 30L, "GITHUB_CREATE_ISSUE", Map.of("owner", "o", "repo", "r", "title", "t"), 77L))
                .isInstanceOf(ConnectorConflictException.class);

        when(humanWaitRepository.findByExecutionIdAndStatus(77L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(approvedWait(999L, 77L)));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 30L, "GITHUB_COMMENT_ISSUE", Map.of("owner", "o", "repo", "r", "issueNumber", 1, "body", "x"), 77L))
                .isInstanceOf(ConnectorConflictException.class);

        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(humanWaitRepository.findByExecutionIdAndStatus(77L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(boundWait(7L, 77L, "GITHUB_CREATE_ISSUE", 30L, Map.of("owner", "o", "repo", "r", "title", "Approved"))));
        when(credentialService.decryptCredentials(active)).thenReturn(Map.of("accessToken", "ghp-live"));
        githubHandler.setHttpExecutor(req -> mockResp(201, "{\"id\":99,\"number\":5,\"state\":\"open\",\"html_url\":\"https://github.com/o/r/issues/5\"}"));

        Map<String, Object> out = connectorService.executeGoogleOperation(
                7L, 30L, "GITHUB_CREATE_ISSUE", Map.of("owner", "o", "repo", "r", "title", "Approved"), 77L);
        assertThat(out).containsEntry("issueNumber", 5);
        assertThat(out.toString()).doesNotContain("ghp-live");
    }

    private HumanWait boundWait(Long userId, Long execId, String op, Long connId, Map<String, Object> params) {
        String hash = ConnectorService.computeActionHash(op, connId, params);
        return HumanWait.builder()
                .id(3L).userId(userId).workflowId(5L).executionId(execId)
                .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                .decisionPayloadJson("{\"approvedOperation\":\"" + op + "\",\"approvedActionHash\":\"" + hash + "\"}")
                .version(0L)
                .prompt("Approve GitHub write").build();
    }
}
