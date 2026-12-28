package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.hitl.HumanWait;
import com.orynx.orchestrator.hitl.HumanWaitRepository;
import com.orynx.orchestrator.hitl.HumanWaitStatus;
import com.orynx.orchestrator.hitl.HumanWaitType;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.event.WorkflowEventRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * End-to-end mocked cross-connector orchestration test covering:
 * Gmail Reply -> Slack Notification -> GitHub Issue Creation,
 * with cryptographic action-hash approval binding, rejection, audit events, and secret redaction.
 */
@ExtendWith(MockitoExtension.class)
class CrossConnectorOrchestrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Mock private ConnectorConnectionRepository connectionRepository;
    @Mock private ConnectorSubscriptionRepository subscriptionRepository;
    @Mock private ConnectorDeliveryRepository deliveryRepository;
    @Mock private WorkflowRepository workflowRepository;
    @Mock private ConnectorCredentialService credentialService;
    @Mock private GoogleOAuthService googleOAuthService;
    @Mock private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Mock private HumanWaitRepository humanWaitRepository;
    @Mock private WorkflowEventRecorder eventRecorder;

    private GmailConnectorHandler gmailHandler;
    private SlackConnectorHandler slackHandler;
    private GitHubConnectorHandler githubHandler;
    private ConnectorService connectorService;

    @BeforeEach
    void setUp() {
        gmailHandler = new GmailConnectorHandler();
        slackHandler = new SlackConnectorHandler();
        githubHandler = new GitHubConnectorHandler();
        connectorService = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(gmailHandler, slackHandler, githubHandler)
        );
        connectorService.setHumanWaitRepository(humanWaitRepository);
        connectorService.setWorkflowEventRecorder(eventRecorder);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> mockResp(int status, String body) {
        HttpResponse<String> r = mock(HttpResponse.class);
        lenient().when(r.statusCode()).thenReturn(status);
        lenient().when(r.body()).thenReturn(body);
        lenient().when(r.headers()).thenReturn(HttpHeaders.of(Map.of(), (k, v) -> true));
        return r;
    }

    @Test
    void fullSupportTriageFlow_gmailReply_slackNotify_githubIssue_recordsSanitizedAudits() {
        Long userId = 7L;
        Long execId = 501L;

        ConnectorConnection gmail = ConnectorConnection.builder()
                .id(1L).userId(userId).provider(ConnectorProviderType.GMAIL)
                .externalAccountId("support@example.com").displayName("Gmail")
                .authType(ConnectorAuthType.OAUTH2)
                .scopes("[\"https://www.googleapis.com/auth/gmail.send\"]")
                .status(ConnectorConnectionStatus.ACTIVE).build();
        ConnectorConnection slack = ConnectorConnection.builder()
                .id(2L).userId(userId).provider(ConnectorProviderType.SLACK)
                .externalAccountId("T123").displayName("Slack")
                .authType(ConnectorAuthType.BOT_TOKEN)
                .scopes("[\"chat:write\"]")
                .status(ConnectorConnectionStatus.ACTIVE).build();
        ConnectorConnection github = ConnectorConnection.builder()
                .id(3L).userId(userId).provider(ConnectorProviderType.GITHUB)
                .externalAccountId("orynx").displayName("GitHub")
                .authType(ConnectorAuthType.GITHUB_APP)
                .scopes("[\"repo\"]")
                .status(ConnectorConnectionStatus.ACTIVE).build();

        when(connectionRepository.findByIdAndUserId(1L, userId)).thenReturn(Optional.of(gmail));
        when(connectionRepository.findByIdAndUserId(2L, userId)).thenReturn(Optional.of(slack));
        when(connectionRepository.findByIdAndUserId(3L, userId)).thenReturn(Optional.of(github));
        when(googleOAuthService.getValidAccessToken(gmail)).thenReturn("gmail-secret-tok");
        when(credentialService.decryptCredentials(slack)).thenReturn(Map.of("botToken", "xoxb-secret-tok"));
        when(credentialService.decryptCredentials(github)).thenReturn(Map.of("accessToken", "ghp-secret-tok"));

        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(
                        boundApproval(99L, userId, execId, "GMAIL_REPLY_MESSAGE", 1L, Map.of("messageId", "m-1", "bodyText", "We are investigating.")),
                        boundApproval(100L, userId, execId, "SLACK_POST_MESSAGE", 2L, Map.of("channel", "C01234567", "text", "Escalated thread th-1")),
                        boundApproval(101L, userId, execId, "GITHUB_CREATE_ISSUE", 3L, Map.of("owner", "o", "repo", "r", "title", "Outage report"))
                ));
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);

        gmailHandler.setHttpExecutor(req -> "GET".equals(req.method())
                ? mockResp(200, "{\"id\":\"m-1\",\"threadId\":\"th-1\",\"payload\":{\"headers\":[{\"name\":\"From\",\"value\":\"alice@example.com\"},{\"name\":\"Subject\",\"value\":\"Outage\"}]}}")
                : mockResp(200, "{\"id\":\"m-reply\",\"threadId\":\"th-1\"}"));
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":true,\"channel\":\"C01234567\",\"ts\":\"1700000000.123456\"}"));
        githubHandler.setHttpExecutor(req -> mockResp(201, "{\"id\":77,\"number\":12,\"state\":\"open\",\"html_url\":\"https://github.com/o/r/issues/12\"}"));

        var r1 = connectorService.executeGoogleOperation(userId, 1L, "GMAIL_REPLY_MESSAGE",
                Map.of("messageId", "m-1", "bodyText", "We are investigating."), execId);
        var r2 = connectorService.executeGoogleOperation(userId, 2L, "SLACK_POST_MESSAGE",
                Map.of("channel", "C01234567", "text", "Escalated thread th-1"), execId);
        var r3 = connectorService.executeGoogleOperation(userId, 3L, "GITHUB_CREATE_ISSUE",
                Map.of("owner", "o", "repo", "r", "title", "Outage report"), execId);

        assertThat(r1).containsEntry("messageId", "m-reply").containsEntry("threadId", "th-1");
        assertThat(r2).containsEntry("ts", "1700000000.123456");
        assertThat(r3).containsEntry("issueNumber", 12);

        ArgumentCaptor<WorkflowEventRecorder.RecordRequest> audits =
                ArgumentCaptor.forClass(WorkflowEventRecorder.RecordRequest.class);
        verify(eventRecorder, times(3)).record(audits.capture());
        List<WorkflowEventRecorder.RecordRequest> recorded = audits.getAllValues();
        assertThat(recorded).extracting(WorkflowEventRecorder.RecordRequest::getEventType)
                .containsExactly("CONNECTOR_ACTION_SUCCESS", "CONNECTOR_ACTION_SUCCESS", "CONNECTOR_ACTION_SUCCESS");
        String allAuditText = recorded.toString();
        assertThat(allAuditText)
                .doesNotContain("gmail-secret-tok")
                .doesNotContain("xoxb-secret-tok")
                .doesNotContain("ghp-secret-tok");
    }

    @Test
    void actionHashBinding_rejectsTamperedParametersAndMismatchedOperation() throws Exception {
        Long userId = 7L;
        Long execId = 601L;
        Map<String, Object> approvedParams = Map.of("channel", "C01234567", "text", "Approved message");
        String hash = ConnectorService.computeActionHash("SLACK_POST_MESSAGE", 2L, approvedParams);
        String decisionJson = JSON.writeValueAsString(Map.of(
                "approvedOperation", "SLACK_POST_MESSAGE",
                "approvedActionHash", hash
        ));

        ConnectorConnection slack = ConnectorConnection.builder()
                .id(2L).userId(userId).provider(ConnectorProviderType.SLACK)
                .externalAccountId("T123").displayName("Slack")
                .authType(ConnectorAuthType.BOT_TOKEN)
                .scopes("[\"chat:write\"]")
                .status(ConnectorConnectionStatus.ACTIVE).build();
        when(connectionRepository.findByIdAndUserId(2L, userId)).thenReturn(Optional.of(slack));
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(101L).userId(userId).workflowId(10L).executionId(execId)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson(decisionJson)
                        .prompt("Approve exact Slack message").build()));

        // Tampered text -> rejected with 409
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE",
                Map.of("channel", "C01234567", "text", "TAMPERED malicious text"), execId))
                .isInstanceOf(ConnectorConflictException.class)
                .hasMessageContaining("does not match");

        // Wrong operation reusing same approval -> rejected with 409
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_UPDATE_MESSAGE",
                Map.of("channel", "C01234567", "ts", "1700000000.123456", "text", "Approved message"), execId))
                .isInstanceOf(ConnectorConflictException.class)
                .hasMessageContaining("does not match");

        // Exact approved operation + parameters -> succeeds
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(credentialService.decryptCredentials(slack)).thenReturn(Map.of("botToken", "xoxb-ok"));
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":true,\"channel\":\"C01234567\",\"ts\":\"1700000009.000001\"}"));
        Map<String, Object> out = connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE", approvedParams, execId);
        assertThat(out).containsEntry("ts", "1700000009.000001");
    }

    @Test
    void strictActionHashBinding_rejectsUnboundAndPartiallyBoundLegacyApprovals() throws Exception {
        Long userId = 7L;
        Long execId = 701L;
        Map<String, Object> params = Map.of("channel", "C01234567", "text", "Hello");
        String hash = ConnectorService.computeActionHash("SLACK_POST_MESSAGE", 2L, params);

        ConnectorConnection slack = ConnectorConnection.builder()
                .id(2L).userId(userId).provider(ConnectorProviderType.SLACK)
                .externalAccountId("T123").displayName("Slack")
                .authType(ConnectorAuthType.BOT_TOKEN)
                .scopes("[\"chat:write\"]")
                .status(ConnectorConnectionStatus.ACTIVE).build();
        when(connectionRepository.findByIdAndUserId(2L, userId)).thenReturn(Optional.of(slack));
        // Do NOT call setStrictActionHashBinding(true) — verify strict mode is ON by default

        // Unbound legacy approval -> rejected
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(201L).userId(userId).workflowId(10L).executionId(execId)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .prompt("Legacy unbound").build()));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE", params, execId))
                .isInstanceOf(ConnectorConflictException.class);

        // Partial approval (missing approvedOperation) -> rejected
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(204L).userId(userId).workflowId(10L).executionId(execId)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson(JSON.writeValueAsString(Map.of("approvedActionHash", hash)))
                        .prompt("Missing op").build()));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE", params, execId))
                .isInstanceOf(ConnectorConflictException.class);

        // Partial approval (missing approvedActionHash) -> rejected
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(202L).userId(userId).workflowId(10L).executionId(execId)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson(JSON.writeValueAsString(Map.of("approvedOperation", "SLACK_POST_MESSAGE")))
                        .prompt("Partial approval").build()));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE", params, execId))
                .isInstanceOf(ConnectorConflictException.class);

        // Fully bound approval -> accepted
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(203L).userId(userId).workflowId(10L).executionId(execId)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson(JSON.writeValueAsString(Map.of(
                                "approvedOperation", "SLACK_POST_MESSAGE",
                                "approvedActionHash", hash
                        )))
                        .prompt("Bound approval").build()));
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(credentialService.decryptCredentials(slack)).thenReturn(Map.of("botToken", "xoxb-ok"));
        slackHandler.setHttpExecutor(req -> mockResp(200, "{\"ok\":true,\"channel\":\"C01234567\",\"ts\":\"1700000010.000001\"}"));
        Map<String, Object> out = connectorService.executeGoogleOperation(
                userId, 2L, "SLACK_POST_MESSAGE", params, execId);
        assertThat(out).containsEntry("ts", "1700000010.000001");
    }

    @Test
    void googleSheetsAndDriveMutations_requireHitlAndRejectTamperedOrUnapproved() {
        Long userId = 7L;
        Long execId = 801L;
        GoogleSheetsConnectorHandler sheetsHandler = mock(GoogleSheetsConnectorHandler.class);
        GoogleDriveConnectorHandler driveHandler = mock(GoogleDriveConnectorHandler.class);
        when(sheetsHandler.providerType()).thenReturn(ConnectorProviderType.GOOGLE_SHEETS);
        when(driveHandler.providerType()).thenReturn(ConnectorProviderType.GOOGLE_DRIVE);
        ConnectorService svc = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(sheetsHandler, driveHandler)
        );
        svc.setHumanWaitRepository(humanWaitRepository);
        svc.setWorkflowEventRecorder(eventRecorder);

        ConnectorConnection sheetsConn = ConnectorConnection.builder()
                .id(50L).userId(userId).provider(ConnectorProviderType.GOOGLE_SHEETS)
                .externalAccountId("acct").displayName("Sheets").authType(ConnectorAuthType.OAUTH2)
                .scopes("[\"https://www.googleapis.com/auth/spreadsheets\"]").status(ConnectorConnectionStatus.ACTIVE).build();
        ConnectorConnection driveConn = ConnectorConnection.builder()
                .id(51L).userId(userId).provider(ConnectorProviderType.GOOGLE_DRIVE)
                .externalAccountId("acct").displayName("Drive").authType(ConnectorAuthType.OAUTH2)
                .scopes("[\"https://www.googleapis.com/auth/drive.file\"]").status(ConnectorConnectionStatus.ACTIVE).build();

        when(connectionRepository.findByIdAndUserId(50L, userId)).thenReturn(Optional.of(sheetsConn));
        when(connectionRepository.findByIdAndUserId(51L, userId)).thenReturn(Optional.of(driveConn));

        // Validation failure (blank title) must NOT consume approval
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 50L, "GOOGLE_SHEETS_CREATE_SPREADSHEET", Map.of("title", "  "), execId))
                .isInstanceOf(ConnectorValidationException.class);
        verify(humanWaitRepository, never()).consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong());

        // Missing approval -> rejected for all 3 mutations
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED)).thenReturn(List.of());
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 50L, "GOOGLE_SHEETS_CREATE_SPREADSHEET", Map.of("title", "Budget"), execId))
                .isInstanceOf(ConnectorConflictException.class);
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 50L, "GOOGLE_SHEETS_UPDATE_VALUES",
                Map.of("spreadsheetId", "ss1", "range", "Sheet1!A1", "values", List.of(List.of("1"))), execId))
                .isInstanceOf(ConnectorConflictException.class);
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 51L, "GOOGLE_DRIVE_CREATE_TEXT_FILE",
                Map.of("name", "notes.txt", "content", "hi"), execId))
                .isInstanceOf(ConnectorConflictException.class);

        // Expired approval -> rejected
        Map<String, Object> driveParams = Map.of("name", "notes.txt", "content", "hi");
        HumanWait expired = boundApproval(301L, userId, execId, "GOOGLE_DRIVE_CREATE_TEXT_FILE", 51L, driveParams);
        expired.setExpiresAt(System.currentTimeMillis() - 5_000L);
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED)).thenReturn(List.of(expired));
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 51L, "GOOGLE_DRIVE_CREATE_TEXT_FILE", driveParams, execId))
                .isInstanceOf(ConnectorConflictException.class);

        // Concurrent single-use consumption: only 1 of 2 callers wins
        HumanWait fresh = boundApproval(302L, userId, execId, "GOOGLE_DRIVE_CREATE_TEXT_FILE", 51L, driveParams);
        when(humanWaitRepository.findByExecutionIdAndStatus(execId, HumanWaitStatus.APPROVED)).thenReturn(List.of(fresh));
        java.util.concurrent.atomic.AtomicBoolean consumed = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(humanWaitRepository.consumeApprovedWaitAtomically(eq(302L), eq(userId), eq(0L), anyString(), anyLong()))
                .thenAnswer(inv -> consumed.compareAndSet(false, true) ? 1 : 0);
        when(googleOAuthService.getValidAccessToken(driveConn)).thenReturn("g-tok");
        when(driveHandler.createTextFile("notes.txt", "hi", "g-tok")).thenReturn(Map.of("fileId", "f1"));

        Map<String, Object> ok = svc.executeGoogleOperation(userId, 51L, "GOOGLE_DRIVE_CREATE_TEXT_FILE", driveParams, execId);
        assertThat(ok).containsEntry("fileId", "f1");
        assertThatThrownBy(() -> svc.executeGoogleOperation(userId, 51L, "GOOGLE_DRIVE_CREATE_TEXT_FILE", driveParams, execId))
                .isInstanceOf(ConnectorConflictException.class)
                .hasMessageContaining("already been consumed");

        // Read-only Sheets op still works without HITL
        when(googleOAuthService.getValidAccessToken(sheetsConn)).thenReturn("g-tok");
        when(sheetsHandler.readValues("ss1", "A1:B2", "g-tok")).thenReturn(Map.of("values", List.of()));
        assertThat(svc.executeGoogleOperation(userId, 50L, "GOOGLE_SHEETS_READ_VALUES",
                Map.of("spreadsheetId", "ss1", "range", "A1:B2"), null)).containsKey("values");
    }

    private HumanWait boundApproval(Long id, Long userId, Long execId, String op, Long connId, Map<String, Object> params) {
        String hash = ConnectorService.computeActionHash(op, connId, params);
        try {
            return HumanWait.builder()
                    .id(id).userId(userId).workflowId(10L).executionId(execId)
                    .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                    .decisionPayloadJson(JSON.writeValueAsString(Map.of(
                            "approvedOperation", op,
                            "approvedActionHash", hash
                    )))
                    .version(0L)
                    .prompt("Approve " + op).build();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
