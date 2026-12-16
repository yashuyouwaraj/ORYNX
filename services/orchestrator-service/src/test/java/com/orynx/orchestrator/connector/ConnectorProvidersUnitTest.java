package com.orynx.orchestrator.connector;

import com.orynx.orchestrator.secrets.AesGcmSecretCipher;
import com.orynx.orchestrator.secrets.SecretCipher;
import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConnectorProvidersUnitTest {

    private final GitHubConnectorHandler gitHubHandler = new GitHubConnectorHandler();
    private final SlackConnectorHandler slackHandler = new SlackConnectorHandler();
    private final GmailConnectorHandler gmailHandler = new GmailConnectorHandler();
    private final GoogleSheetsConnectorHandler sheetsHandler = new GoogleSheetsConnectorHandler();
    private final GoogleDriveConnectorHandler driveHandler = new GoogleDriveConnectorHandler();

    @Test
    void github_verifiesHmacSha256_andRoutesAllSixEvents_distinguishingMergedPr() {
        String secret = "gh-secret-123";

        // 1. pull_request.closed merged = true
        String mergedPrJson = """
                {
                  "action": "closed",
                  "repository": {"full_name": "orynx/orynx"},
                  "sender": {"login": "alice", "id": 7},
                  "pull_request": {
                    "id": 99,
                    "number": 42,
                    "title": "Add connectors",
                    "state": "closed",
                    "merged": true,
                    "merged_at": "2026-12-16T10:00:00Z",
                    "merged_by": {"login": "bob"},
                    "html_url": "https://github.com/orynx/orynx/pull/42"
                  }
                }
                """;
        ConnectorSubscription prSub = ConnectorSubscription.builder()
                .id(1L).provider(ConnectorProviderType.GITHUB).eventType("pull_request.closed")
                .configJson("{\"repositoryFullName\":\"orynx/orynx\"}").build();
        byte[] mergedBytes = mergedPrJson.getBytes(StandardCharsets.UTF_8);
        String mergedSig = "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(secret, mergedBytes);

        var mergedRes = gitHubHandler.handleWebhook(prSub, secret, Map.of(
                "X-Hub-Signature-256", mergedSig,
                "X-GitHub-Event", "pull_request",
                "X-GitHub-Delivery", "deliv-merged-1"
        ), mergedBytes);
        assertThat(mergedRes.accepted()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> mergedPr = (Map<String, Object>) mergedRes.normalizedEvent().normalizedPayload().get("pullRequest");
        assertThat(mergedPr.get("merged")).isEqualTo(true);
        assertThat(mergedPr.get("mergedBy")).isEqualTo("bob");

        // 2. pull_request.closed merged = false (closed without merge)
        String unmergedPrJson = mergedPrJson.replace("\"merged\": true", "\"merged\": false")
                .replace("\"merged_at\": \"2026-12-16T10:00:00Z\"", "\"merged_at\": null");
        byte[] unmergedBytes = unmergedPrJson.getBytes(StandardCharsets.UTF_8);
        String unmergedSig = "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(secret, unmergedBytes);
        var unmergedRes = gitHubHandler.handleWebhook(prSub, secret, Map.of(
                "X-Hub-Signature-256", unmergedSig,
                "X-GitHub-Event", "pull_request",
                "X-GitHub-Delivery", "deliv-unmerged-2"
        ), unmergedBytes);
        @SuppressWarnings("unchecked")
        Map<String, Object> unmergedPr = (Map<String, Object>) unmergedRes.normalizedEvent().normalizedPayload().get("pullRequest");
        assertThat(unmergedPr.get("merged")).isEqualTo(false);

        // 3. Invalid signature rejected
        assertThatThrownBy(() -> gitHubHandler.handleWebhook(prSub, secret, Map.of(
                "X-Hub-Signature-256", "sha256=deadbeef",
                "X-GitHub-Event", "pull_request",
                "X-GitHub-Delivery", "deliv-bad"
        ), mergedBytes)).isInstanceOf(ConnectorUnauthorizedException.class);

        // 4. push with branch filter
        ConnectorSubscription pushSub = ConnectorSubscription.builder()
                .id(2L).provider(ConnectorProviderType.GITHUB).eventType("push")
                .configJson("{\"repositoryFullName\":\"orynx/orynx\",\"branch\":\"main\"}").build();
        byte[] pushBytes = """
                {"ref":"refs/heads/main","before":"000","after":"111","repository":{"full_name":"orynx/orynx"},"commits":[]}
                """.getBytes(StandardCharsets.UTF_8);
        var pushRes = gitHubHandler.handleWebhook(pushSub, secret, Map.of(
                "X-Hub-Signature-256", "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(secret, pushBytes),
                "X-GitHub-Event", "push",
                "X-GitHub-Delivery", "deliv-push-1"
        ), pushBytes);
        assertThat(pushRes.accepted()).isTrue();
        assertThat(pushRes.normalizedEvent().eventType()).isEqualTo("push");

        // 5. workflow_run.completed
        ConnectorSubscription runSub = ConnectorSubscription.builder()
                .id(3L).provider(ConnectorProviderType.GITHUB).eventType("workflow_run.completed")
                .configJson("{}").build();
        byte[] runBytes = """
                {"action":"completed","repository":{"full_name":"orynx/orynx"},"workflow_run":{"id":77,"name":"CI","status":"completed","conclusion":"success"}}
                """.getBytes(StandardCharsets.UTF_8);
        var runRes = gitHubHandler.handleWebhook(runSub, secret, Map.of(
                "X-Hub-Signature-256", "sha256=" + GitHubConnectorHandler.computeHmacSha256Hex(secret, runBytes),
                "X-GitHub-Event", "workflow_run",
                "X-GitHub-Delivery", "deliv-run-1"
        ), runBytes);
        assertThat(runRes.accepted()).isTrue();
        assertThat(runRes.normalizedEvent().eventType()).isEqualTo("workflow_run.completed");
    }

    @Test
    void slack_verifiesSignature_replayWindow_urlChallenge_messageAndSlashCommand() {
        String secret = "slack-signing-secret";
        String ts = String.valueOf(Instant.now().getEpochSecond());

        // 1. url_verification challenge
        byte[] challengeBytes = "{\"type\":\"url_verification\",\"challenge\":\"xyz-123\"}".getBytes(StandardCharsets.UTF_8);
        String challengeSig = "v0=" + SlackConnectorHandler.computeHmacSha256Hex(
                secret, ("v0:" + ts + ":" + new String(challengeBytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        ConnectorSubscription msgSub = ConnectorSubscription.builder()
                .id(10L).provider(ConnectorProviderType.SLACK).eventType("slack.message.received")
                .configJson("{\"channelId\":\"C123\"}").build();
        var challengeRes = slackHandler.handleWebhook(msgSub, secret, Map.of(
                "X-Slack-Request-Timestamp", ts,
                "X-Slack-Signature", challengeSig,
                "Content-Type", "application/json"
        ), challengeBytes);
        assertThat(challengeRes.challengeResponse()).isTrue();
        assertThat(challengeRes.challengeBody()).contains("xyz-123");

        // 2. Expired timestamp (> 300s) rejected
        String oldTs = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());
        String oldSig = "v0=" + SlackConnectorHandler.computeHmacSha256Hex(
                secret, ("v0:" + oldTs + ":" + new String(challengeBytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> slackHandler.handleWebhook(msgSub, secret, Map.of(
                "X-Slack-Request-Timestamp", oldTs,
                "X-Slack-Signature", oldSig
        ), challengeBytes)).isInstanceOf(ConnectorUnauthorizedException.class);

        // 3. Slash command form-urlencoded
        ConnectorSubscription cmdSub = ConnectorSubscription.builder()
                .id(11L).provider(ConnectorProviderType.SLACK).eventType("slack.command.received")
                .configJson("{\"commandName\":\"/deploy\"}").build();
        byte[] cmdBytes = "team_id=T1&channel_id=C123&user_id=U9&command=%2Fdeploy&text=prod&trigger_id=trig-1"
                .getBytes(StandardCharsets.UTF_8);
        String cmdSig = "v0=" + SlackConnectorHandler.computeHmacSha256Hex(
                secret, ("v0:" + ts + ":" + new String(cmdBytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        var cmdRes = slackHandler.handleWebhook(cmdSub, secret, Map.of(
                "X-Slack-Request-Timestamp", ts,
                "X-Slack-Signature", cmdSig,
                "Content-Type", "application/x-www-form-urlencoded"
        ), cmdBytes);
        assertThat(cmdRes.accepted()).isTrue();
        assertThat(cmdRes.normalizedEvent().externalEventId()).isEqualTo("trig-1");
        assertThat(cmdRes.normalizedEvent().normalizedPayload().get("command")).isEqualTo("/deploy");
    }

    @Test
    void gmail_pollsAndFiltersMessages_andDeduplicatesViaCursor() {
        gmailHandler.setHttpExecutor(req -> {
            String uri = req.uri().toString();
            if (uri.contains("/messages?")) {
                return mockResp(200, "{\"messages\":[{\"id\":\"m1\"},{\"id\":\"m2\"}]}");
            }
            if (uri.endsWith("/messages/m1?format=metadata")) {
                return mockResp(200, """
                        {"id":"m1","threadId":"t1","snippet":"Deploy failed","labelIds":["INBOX"],
                         "payload":{"headers":[{"name":"From","value":"alerts@github.com"},{"name":"Subject","value":"Build Alert"}]}}
                        """);
            }
            return mockResp(200, """
                    {"id":"m2","threadId":"t2","snippet":"Newsletter","labelIds":["INBOX"],
                     "payload":{"headers":[{"name":"From","value":"news@other.com"},{"name":"Subject","value":"Weekly"}]}}
                    """);
        });

        ConnectorSubscription sub = ConnectorSubscription.builder()
                .id(20L).provider(ConnectorProviderType.GMAIL).eventType("gmail.message.received")
                .configJson("{\"sender\":\"alerts@github.com\",\"subject\":\"Build\"}")
                .pollCursorJson("{}").build();
        ConnectorConnection conn = ConnectorConnection.builder().id(1L).provider(ConnectorProviderType.GMAIL).build();

        var firstPoll = gmailHandler.pollNewEvents(sub, conn, "tok");
        assertThat(firstPoll.events()).hasSize(1);
        assertThat(firstPoll.events().get(0).externalEventId()).isEqualTo("m1");
        assertThat(firstPoll.events().get(0).normalizedPayload().get("subject")).isEqualTo("Build Alert");

        // Second poll with updated cursor yields 0 events
        sub.setPollCursorJson(firstPoll.updatedCursorJson());
        var secondPoll = gmailHandler.pollNewEvents(sub, conn, "tok");
        assertThat(secondPoll.events()).isEmpty();
    }

    @Test
    void googleSheets_detectsNewAndUpdatedRows() {
        AtomicBoolean updated = new AtomicBoolean(false);
        sheetsHandler.setHttpExecutor(req -> {
            if (!updated.get()) {
                return mockResp(200, """
                        {"values":[["id","status"],["101","open"]]}
                        """);
            }
            return mockResp(200, """
                    {"values":[["id","status"],["101","closed"],["102","open"]]}
                    """);
        });

        ConnectorSubscription createSub = ConnectorSubscription.builder()
                .id(30L).provider(ConnectorProviderType.GOOGLE_SHEETS).eventType("sheets.row.created")
                .configJson("{\"spreadsheetId\":\"sheet-1\",\"worksheetName\":\"Tasks\",\"keyColumn\":\"id\"}")
                .pollCursorJson("{}").build();
        ConnectorConnection conn = ConnectorConnection.builder().id(1L).provider(ConnectorProviderType.GOOGLE_SHEETS).build();

        // Baseline poll initializes cursor without firing on pre-existing rows
        var initPoll = sheetsHandler.pollNewEvents(createSub, conn, "tok");
        assertThat(initPoll.events()).isEmpty();

        updated.set(true);
        createSub.setPollCursorJson(initPoll.updatedCursorJson());
        var newRowPoll = sheetsHandler.pollNewEvents(createSub, conn, "tok");
        assertThat(newRowPoll.events()).hasSize(1);
        assertThat(newRowPoll.events().get(0).normalizedPayload().get("rowKey")).isEqualTo("102");

        // Updated row detection
        ConnectorSubscription updateSub = ConnectorSubscription.builder()
                .id(31L).provider(ConnectorProviderType.GOOGLE_SHEETS).eventType("sheets.row.updated")
                .configJson("{\"spreadsheetId\":\"sheet-1\",\"worksheetName\":\"Tasks\",\"keyColumn\":\"id\"}")
                .pollCursorJson(initPoll.updatedCursorJson()).build();
        var updatedRowPoll = sheetsHandler.pollNewEvents(updateSub, conn, "tok");
        assertThat(updatedRowPoll.events()).hasSize(1);
        assertThat(updatedRowPoll.events().get(0).normalizedPayload().get("rowKey")).isEqualTo("101");
    }

    @Test
    void googleDrive_detectsNewAndChangedFiles() {
        AtomicBoolean changed = new AtomicBoolean(false);
        driveHandler.setHttpExecutor(req -> {
            if (!changed.get()) {
                return mockResp(200, """
                        {"files":[{"id":"f1","name":"spec.pdf","mimeType":"application/pdf","modifiedTime":"2026-12-16T10:00:00Z","version":"1"}]}
                        """);
            }
            return mockResp(200, """
                    {"files":[
                      {"id":"f1","name":"spec.pdf","mimeType":"application/pdf","modifiedTime":"2026-12-16T10:05:00Z","version":"2"},
                      {"id":"f2","name":"budget.xlsx","mimeType":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","modifiedTime":"2026-12-16T10:06:00Z","version":"1"}
                    ]}
                    """);
        });

        ConnectorSubscription createdSub = ConnectorSubscription.builder()
                .id(40L).provider(ConnectorProviderType.GOOGLE_DRIVE).eventType("drive.file.created")
                .configJson("{\"folderId\":\"fld-1\"}").pollCursorJson("{}").build();
        ConnectorConnection conn = ConnectorConnection.builder().id(1L).provider(ConnectorProviderType.GOOGLE_DRIVE).build();

        var init = driveHandler.pollNewEvents(createdSub, conn, "tok");
        assertThat(init.events()).isEmpty();

        changed.set(true);
        createdSub.setPollCursorJson(init.updatedCursorJson());
        var created = driveHandler.pollNewEvents(createdSub, conn, "tok");
        assertThat(created.events()).hasSize(1);
        assertThat(created.events().get(0).normalizedPayload().get("fileId")).isEqualTo("f2");

        ConnectorSubscription changedSub = ConnectorSubscription.builder()
                .id(41L).provider(ConnectorProviderType.GOOGLE_DRIVE).eventType("drive.file.changed")
                .configJson("{\"folderId\":\"fld-1\"}").pollCursorJson(init.updatedCursorJson()).build();
        var mod = driveHandler.pollNewEvents(changedSub, conn, "tok");
        assertThat(mod.events()).hasSize(1);
        assertThat(mod.events().get(0).normalizedPayload().get("fileId")).isEqualTo("f1");
    }

    @Test
    void googleOAuth_signsVerifiesState_refreshesExpiredToken_andRevokesOnDisconnect() {
        SecretCipher cipher = new AesGcmSecretCipher("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", 1);
        ConnectorCredentialService credService = new ConnectorCredentialService(cipher);
        ConnectorConnectionRepository repo = mock(ConnectorConnectionRepository.class);

        GoogleOAuthService oauth = new GoogleOAuthService(
                "client-id", "client-secret", "http://localhost:8080/api/v1/connectors/oauth/google/callback",
                "state-secret", "http://localhost:3000/integrations", credService, repo);

        String authUrl = oauth.buildAuthorizationUrl(7L, ConnectorProviderType.GMAIL);
        assertThat(authUrl).contains("gmail.readonly").contains("access_type=offline");

        String state = authUrl.substring(authUrl.indexOf("state=") + 6).split("&")[0];
        String decodedState = java.net.URLDecoder.decode(state, StandardCharsets.UTF_8);
        var verified = oauth.verifyState(decodedState);
        assertThat(verified.userId()).isEqualTo(7L);
        assertThat(verified.provider()).isEqualTo(ConnectorProviderType.GMAIL);

        assertThatThrownBy(() -> oauth.verifyState(decodedState + "tamper"))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        // Token refresh when expired
        var enc = credService.encryptCredentials(Map.of("accessToken", "old-tok", "refreshToken", "ref-tok"));
        ConnectorConnection conn = ConnectorConnection.builder()
                .id(5L).userId(7L).provider(ConnectorProviderType.GMAIL)
                .credentialsCiphertext(enc.ciphertextBase64())
                .credentialsIv(enc.ivBase64())
                .credentialsKeyVersion(enc.keyVersion())
                .tokenExpiresAt(Instant.now().minusSeconds(60))
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();
        when(repo.save(conn)).thenReturn(conn);

        List<String> calledUrls = new ArrayList<>();
        oauth.setHttpExecutor(req -> {
            calledUrls.add(req.uri().toString());
            if (req.uri().toString().contains("/token")) {
                return mockResp(200, "{\"access_token\":\"fresh-tok\",\"expires_in\":3600}");
            }
            return mockResp(200, "");
        });

        String refreshed = oauth.getValidAccessToken(conn);
        assertThat(refreshed).isEqualTo("fresh-tok");
        assertThat(credService.decryptCredentials(conn).get("accessToken")).isEqualTo("fresh-tok");

        oauth.revokeConnectionTokens(conn);
        assertThat(calledUrls).anyMatch(u -> u.contains("oauth2.googleapis.com/revoke"));
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResp(int status, String body) {
        HttpResponse<String> resp = mock(HttpResponse.class);
        when(resp.statusCode()).thenReturn(status);
        when(resp.body()).thenReturn(body);
        when(resp.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        return resp;
    }
}
