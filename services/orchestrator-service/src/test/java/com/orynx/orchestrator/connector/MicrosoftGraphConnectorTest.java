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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MicrosoftGraphConnectorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Mock private ConnectorConnectionRepository connectionRepository;
    @Mock private ConnectorSubscriptionRepository subscriptionRepository;
    @Mock private ConnectorDeliveryRepository deliveryRepository;
    @Mock private WorkflowRepository workflowRepository;
    @Mock private ConnectorCredentialService credentialService;
    @Mock private GoogleOAuthService googleOAuthService;
    @Mock private MicrosoftOAuthService microsoftOAuthService;
    @Mock private ConnectorDeliveryDispatcher deliveryDispatcher;
    @Mock private HumanWaitRepository humanWaitRepository;
    @Mock private WorkflowEventRecorder eventRecorder;

    private MicrosoftGraphConnectorHandler handler;
    private ConnectorService connectorService;

    @BeforeEach
    void setUp() {
        handler = new MicrosoftGraphConnectorHandler();
        connectorService = new ConnectorService(
                connectionRepository, subscriptionRepository, deliveryRepository,
                workflowRepository, credentialService, googleOAuthService,
                deliveryDispatcher, List.of(handler)
        );
        connectorService.setMicrosoftOAuthService(microsoftOAuthService);
        connectorService.setHumanWaitRepository(humanWaitRepository);
        connectorService.setWorkflowEventRecorder(eventRecorder);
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

    private ConnectorConnection msConn(Long userId, String scopesJson, ConnectorConnectionStatus status) {
        return ConnectorConnection.builder()
                .id(40L).userId(userId).provider(ConnectorProviderType.MICROSOFT_ONEDRIVE)
                .externalAccountId("ms-tenant-1").displayName("M365")
                .authType(ConnectorAuthType.OAUTH2).scopes(scopesJson)
                .status(status).build();
    }

    @Test
    void oauthStateSignAndVerify_rejectsTampering() {
        MicrosoftOAuthService oauth = new MicrosoftOAuthService(
                "cid", "csec", "tenant-1", "http://localhost/cb", "state-secret-123456",
                credentialService, connectionRepository
        );
        String url = oauth.buildAuthorizationUrl(7L);
        assertThat(url).contains("login.microsoftonline.com/tenant-1").contains("Files.ReadWrite");
        String state = oauth.signState(7L, "tenant-1", (System.currentTimeMillis() / 1000) + 300);
        MicrosoftOAuthService.OAuthStatePayload parsed = oauth.verifyState(state);
        assertThat(parsed.userId()).isEqualTo(7L);
        assertThat(parsed.tenantId()).isEqualTo("tenant-1");
        assertThatThrownBy(() -> oauth.verifyState(state + "tamper"))
                .isInstanceOf(ConnectorUnauthorizedException.class);
        // Single-use nonce replay protection
        assertThat(oauth.verifyAndConsumeState(state).userId()).isEqualTo(7L);
        assertThatThrownBy(() -> oauth.verifyAndConsumeState(state))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("already been used");
        String expired = oauth.signState(7L, "tenant-1", (System.currentTimeMillis() / 1000) - 10);
        assertThatThrownBy(() -> oauth.verifyAndConsumeState(expired))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("expired");
    }

    @Test
    void oneDriveActions_allFiveWorkWithPagination() {
        handler.setHttpExecutor(req -> {
            String u = req.uri().toString();
            if (u.contains("/children") && "GET".equals(req.method())) {
                return mockResp(200, "{\"value\":[{\"id\":\"item1\",\"name\":\"report.xlsx\"}],\"@odata.nextLink\":\"https://graph.microsoft.com/v1.0/next\"}");
            }
            if (u.contains("/search(")) {
                return mockResp(200, "{\"value\":[{\"id\":\"item2\",\"name\":\"budget.xlsx\"}]}");
            }
            if ("PUT".equals(req.method())) {
                return mockResp(201, "{\"id\":\"item3\",\"name\":\"upload.txt\",\"size\":5,\"webUrl\":\"https://onedrive/3\"}");
            }
            if ("POST".equals(req.method())) {
                return mockResp(201, "{\"id\":\"dir1\",\"name\":\"Reports\",\"webUrl\":\"https://onedrive/dir1\"}");
            }
            return mockResp(200, "{\"id\":\"item1\",\"name\":\"report.xlsx\",\"size\":123}");
        });

        assertThat(handler.listFiles("ms-tok", Map.of("top", 10)))
                .containsKey("items").containsEntry("nextLink", "https://graph.microsoft.com/v1.0/next");
        assertThat(handler.getFile("ms-tok", Map.of("itemId", "item1"))).containsEntry("name", "report.xlsx");
        assertThat(handler.uploadFile("ms-tok", Map.of("fileName", "upload.txt", "content", "hello"))).containsEntry("itemId", "item3");
        assertThat(handler.createFolder("ms-tok", Map.of("name", "Reports"))).containsEntry("itemId", "dir1");
        assertThat(handler.searchFiles("ms-tok", Map.of("query", "budget"))).containsKey("items");
    }

    @Test
    void excelActions_allFiveWork() {
        handler.setHttpExecutor(req -> {
            String u = req.uri().toString();
            if (u.endsWith("/worksheets")) {
                return mockResp(200, "{\"value\":[{\"name\":\"Sheet1\"}]}");
            }
            if (u.contains("/range(") && "GET".equals(req.method())) {
                return mockResp(200, "{\"address\":\"Sheet1!A1:B2\",\"values\":[[\"a\",\"b\"],[1,2]]}");
            }
            if (u.contains("/range(") && "PATCH".equals(req.method())) {
                return mockResp(200, "{\"address\":\"Sheet1!A1:B1\"}");
            }
            if (u.contains("/rows/add")) {
                return mockResp(201, "{\"index\":3}");
            }
            return mockResp(201, "{\"id\":\"wb1\",\"name\":\"NewBook.xlsx\"}");
        });

        assertThat(handler.listWorksheets("ms-tok", Map.of("itemId", "wb1"))).containsKey("worksheets");
        assertThat(handler.readRange("ms-tok", Map.of("itemId", "wb1", "worksheet", "Sheet1", "range", "A1:B2")))
                .containsEntry("address", "Sheet1!A1:B2");
        assertThat(handler.writeRange("ms-tok", Map.of("itemId", "wb1", "worksheet", "Sheet1", "range", "A1:B1", "values", List.of(List.of("x", "y")))))
                .containsEntry("address", "Sheet1!A1:B1");
        assertThat(handler.appendRows("ms-tok", Map.of("itemId", "wb1", "worksheet", "Sheet1", "table", "T1", "values", List.of(List.of(1, 2)))))
                .containsEntry("index", 3);
        assertThat(handler.createWorkbook("ms-tok", Map.of("fileName", "NewBook")))
                .containsEntry("operation", "EXCEL_CREATE_WORKBOOK");
    }

    @Test
    void validatesInputsAndClassifiesGraphErrors() {
        assertThatThrownBy(() -> handler.uploadFile("tok", Map.of("fileName", "../evil.txt", "content", "x")))
                .isInstanceOf(ConnectorValidationException.class);
        assertThatThrownBy(() -> handler.readRange("tok", Map.of("itemId", "wb1", "worksheet", "S1", "range", "BAD!")))
                .isInstanceOf(ConnectorValidationException.class);

        handler.setHttpExecutor(req -> mockResp(429, "{}", Map.of("Retry-After", List.of("15"))));
        assertThatThrownBy(() -> handler.listFiles("tok", Map.of()))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("Retry-After=15");

        handler.setHttpExecutor(req -> mockResp(401, "{}"));
        assertThatThrownBy(() -> handler.listFiles("tok", Map.of()))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        handler.setHttpExecutor(req -> mockResp(403, "{}"));
        assertThatThrownBy(() -> handler.listFiles("tok", Map.of()))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        handler.setHttpExecutor(req -> mockResp(404, "{}"));
        assertThatThrownBy(() -> handler.getFile("tok", Map.of("itemId", "missing1")))
                .isInstanceOf(ConnectorNotFoundException.class);
    }

    @Test
    void connectorService_enforcesScopeHitlActionHashAndAudits() throws Exception {
        ConnectorConnection readOnly = msConn(7L, "[\"Files.Read\"]", ConnectorConnectionStatus.ACTIVE);
        when(connectionRepository.findByIdAndUserId(40L, 7L)).thenReturn(Optional.of(readOnly));
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 40L, "EXCEL_WRITE_RANGE",
                Map.of("itemId", "wb1", "worksheet", "S1", "range", "A1:A1", "values", List.of(List.of("v"))), 90L))
                .isInstanceOf(ConnectorUnauthorizedException.class).hasMessageContaining("Files.ReadWrite");

        ConnectorConnection rw = msConn(7L, "[\"Files.ReadWrite\"]", ConnectorConnectionStatus.ACTIVE);
        when(connectionRepository.findByIdAndUserId(40L, 7L)).thenReturn(Optional.of(rw));
        Map<String, Object> params = Map.of("itemId", "wb1", "worksheet", "S1", "range", "A1:A1", "values", List.of(List.of("v")));
        String hash = ConnectorService.computeActionHash("EXCEL_WRITE_RANGE", 40L, params);

        when(humanWaitRepository.findByExecutionIdAndStatus(90L, HumanWaitStatus.APPROVED))
                .thenReturn(List.of(HumanWait.builder()
                        .id(5L).userId(7L).workflowId(1L).executionId(90L)
                        .waitType(HumanWaitType.APPROVAL).status(HumanWaitStatus.APPROVED)
                        .decisionPayloadJson(JSON.writeValueAsString(Map.of(
                                "approvedOperation", "EXCEL_WRITE_RANGE",
                                "approvedActionHash", hash
                        )))
                        .prompt("Approve Excel update").build()));

        // Tampered parameter -> rejected
        assertThatThrownBy(() -> connectorService.executeGoogleOperation(
                7L, 40L, "EXCEL_WRITE_RANGE",
                Map.of("itemId", "wb1", "worksheet", "S1", "range", "A1:A1", "values", List.of(List.of("EVIL"))), 90L))
                .isInstanceOf(ConnectorConflictException.class);

        // Exact approved parameters -> succeeds + audit emitted without token
        when(humanWaitRepository.consumeApprovedWaitAtomically(anyLong(), anyLong(), anyLong(), anyString(), anyLong()))
                .thenReturn(1);
        when(microsoftOAuthService.getValidAccessToken(rw)).thenReturn("ms-secret-tok");
        handler.setHttpExecutor(req -> mockResp(200, "{\"address\":\"S1!A1:A1\"}"));
        Map<String, Object> out = connectorService.executeGoogleOperation(
                7L, 40L, "EXCEL_WRITE_RANGE", params, 90L);
        assertThat(out).containsEntry("address", "S1!A1:A1");
        assertThat(out.toString()).doesNotContain("ms-secret-tok");
        verify(eventRecorder).record(any());
    }

    @Test
    void oauthState_requiresSharedReplayStoreInProductionStagingOrDocker() {
        for (String profile : List.of("production", "staging", "docker")) {
            MicrosoftOAuthService oauth = new MicrosoftOAuthService(
                    "cid", "csec", "tenant-1", "http://localhost/cb", "state-secret-123456",
                    credentialService, connectionRepository
            );
            oauth.setReplayStoreConfig(false, profile);
            String state = oauth.signState(7L, "tenant-1", (System.currentTimeMillis() / 1000) + 300);
            assertThatThrownBy(() -> oauth.verifyAndConsumeState(state))
                    .isInstanceOf(ConnectorUnauthorizedException.class)
                    .hasMessageContaining("Shared Microsoft OAuth state replay store is required");
        }
    }

    @Test
    void oauthState_usesRedisAtomicallyFailsClosedAndRejectsMalformedBase64() {
        MicrosoftOAuthService oauth = new MicrosoftOAuthService(
                "cid", "csec", "tenant-1", "http://localhost/cb", "state-secret-123456",
                credentialService, connectionRepository
        );
        assertThatThrownBy(() -> oauth.verifyState("!!!bad-b64!!!.deadbeef"))
                .isInstanceOf(ConnectorUnauthorizedException.class);

        org.springframework.data.redis.core.StringRedisTemplate redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops = mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        oauth.setRedisTemplate(redis);

        String state = oauth.signState(7L, "tenant-1", (System.currentTimeMillis() / 1000) + 300);
        when(ops.setIfAbsent(startsWith("orynx:oauth:state:nonce:microsoft:"), eq("1"), any(java.time.Duration.class)))
                .thenReturn(Boolean.TRUE)
                .thenReturn(Boolean.FALSE)
                .thenThrow(new RuntimeException("redis down"));

        assertThat(oauth.verifyAndConsumeState(state).userId()).isEqualTo(7L);
        assertThatThrownBy(() -> oauth.verifyAndConsumeState(state))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("already been used");
        assertThatThrownBy(() -> oauth.verifyAndConsumeState(state))
                .isInstanceOf(ConnectorUnauthorizedException.class)
                .hasMessageContaining("unavailable");
    }
}
