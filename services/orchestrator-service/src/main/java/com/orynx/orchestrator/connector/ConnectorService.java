package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.secrets.SecretCipher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ConnectorService {

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private final ConnectorConnectionRepository connectionRepository;
    private final ConnectorSubscriptionRepository subscriptionRepository;
    private final ConnectorDeliveryRepository deliveryRepository;
    private final WorkflowRepository workflowRepository;
    private final ConnectorCredentialService credentialService;
    private final GoogleOAuthService googleOAuthService;
    private final ConnectorDeliveryDispatcher deliveryDispatcher;
    private final Map<ConnectorProviderType, ConnectorProviderHandler> handlers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.hitl.HumanWaitRepository humanWaitRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MicrosoftOAuthService microsoftOAuthService;

    @org.springframework.beans.factory.annotation.Value("${orynx.connectors.hitl.strict-action-hash-binding:true}")
    private boolean strictActionHashBinding = true;

    void setStrictActionHashBinding(boolean strictActionHashBinding) {
        this.strictActionHashBinding = strictActionHashBinding;
    }

    void setHumanWaitRepository(com.orynx.orchestrator.hitl.HumanWaitRepository humanWaitRepository) {
        this.humanWaitRepository = humanWaitRepository;
    }

    void setWorkflowEventRecorder(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder) {
        this.workflowEventRecorder = workflowEventRecorder;
    }

    void setMicrosoftOAuthService(MicrosoftOAuthService microsoftOAuthService) {
        this.microsoftOAuthService = microsoftOAuthService;
    }

    public ConnectorService(
            ConnectorConnectionRepository connectionRepository,
            ConnectorSubscriptionRepository subscriptionRepository,
            ConnectorDeliveryRepository deliveryRepository,
            WorkflowRepository workflowRepository,
            ConnectorCredentialService credentialService,
            GoogleOAuthService googleOAuthService,
            ConnectorDeliveryDispatcher deliveryDispatcher,
            List<ConnectorProviderHandler> handlerList
    ) {
        this.connectionRepository = connectionRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.deliveryRepository = deliveryRepository;
        this.workflowRepository = workflowRepository;
        this.credentialService = credentialService;
        this.googleOAuthService = googleOAuthService;
        this.deliveryDispatcher = deliveryDispatcher;
        this.handlers = handlerList.stream()
                .collect(Collectors.toMap(ConnectorProviderHandler::providerType, Function.identity()));
    }

    public List<ConnectorDtos.ProviderDescriptorResponse> listProviders() {
        List<ConnectorDtos.ProviderDescriptorResponse> list = new ArrayList<>();
        for (ConnectorProviderType type : ConnectorProviderType.values()) {
            ConnectorProviderHandler h = handlers.get(type);
            if (h != null) {
                String notes = h.deliveryMode() == ConnectorProviderHandler.DeliveryMode.POLLING
                        ? "Polling-based ingestion (min interval 15s; not real-time push)"
                        : "Webhook-based real-time ingestion with HMAC-SHA256 verification";
                list.add(new ConnectorDtos.ProviderDescriptorResponse(
                        type.name(),
                        h.displayName(),
                        "SUPPORTED",
                        h.deliveryMode().name(),
                        h.supportedAuthTypes().stream().map(Enum::name).toList(),
                        h.supportedEvents(),
                        notes
                ));
            }
        }
        return list;
    }

    public List<ConnectorDtos.ConnectionResponse> listConnections(Long userId, ConnectorProviderType provider) {
        List<ConnectorConnection> rows = provider != null
                ? connectionRepository.findByUserIdAndProviderOrderByCreatedAtDescIdDesc(userId, provider)
                : connectionRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId);
        return rows.stream().map(this::toConnectionResponse).toList();
    }

    @Transactional
    public ConnectorDtos.ConnectionResponse createConnection(Long userId, ConnectorDtos.CreateConnectionRequest req) {
        ConnectorProviderHandler handler = requireHandler(req.provider());
        if (!handler.supportedAuthTypes().contains(req.authType())) {
            throw new ConnectorValidationException(
                    "Auth type " + req.authType() + " is not supported for " + req.provider());
        }
        Optional<ConnectorConnection> existing = connectionRepository
                .findByUserIdAndProviderAndExternalAccountId(userId, req.provider(), req.externalAccountId().trim());
        if (existing.isPresent()) {
            throw new ConnectorConflictException(
                    "Connection already exists for " + req.provider() + " account " + req.externalAccountId());
        }

        SecretCipher.EncryptedPayload encrypted = credentialService.encryptCredentials(req.credentials());
        ConnectorConnection entity = ConnectorConnection.builder()
                .userId(userId)
                .provider(req.provider())
                .displayName(req.displayName().trim())
                .externalAccountId(req.externalAccountId().trim())
                .authType(req.authType())
                .scopes(writeJson(req.scopes() != null ? req.scopes() : List.of()))
                .credentialsCiphertext(encrypted.ciphertextBase64())
                .credentialsIv(encrypted.ivBase64())
                .credentialsKeyVersion(encrypted.keyVersion())
                .metadataJson(writeJson(req.metadata() != null ? req.metadata() : Map.of()))
                .status(ConnectorConnectionStatus.ACTIVE)
                .build();

        return toConnectionResponse(connectionRepository.save(entity));
    }

    @Transactional
    public ConnectorDtos.ConnectionResponse completeMicrosoftOAuthCallback(String code, String state) {
        if (microsoftOAuthService == null) {
            throw new IllegalStateException("MicrosoftOAuthService unavailable");
        }
        MicrosoftOAuthService.OAuthStatePayload statePayload = microsoftOAuthService.verifyAndConsumeState(state);
        MicrosoftOAuthService.OAuthTokenResult tokens = microsoftOAuthService.exchangeAuthorizationCode(code);

        String accountId = statePayload.tenantId() + ":" + statePayload.userId();
        ConnectorConnection conn = connectionRepository
                .findByUserIdAndProviderAndExternalAccountId(
                        statePayload.userId(), ConnectorProviderType.MICROSOFT_ONEDRIVE, accountId)
                .orElseGet(() -> ConnectorConnection.builder()
                        .userId(statePayload.userId())
                        .provider(ConnectorProviderType.MICROSOFT_ONEDRIVE)
                        .externalAccountId(accountId)
                        .authType(ConnectorAuthType.OAUTH2)
                        .build());

        Map<String, Object> creds = new LinkedHashMap<>();
        creds.put("accessToken", tokens.accessToken());
        if (tokens.refreshToken() != null && !tokens.refreshToken().isBlank()) {
            creds.put("refreshToken", tokens.refreshToken());
        } else if (conn.getId() != null) {
            Map<String, Object> existing = credentialService.decryptCredentials(conn);
            Object existingRefresh = existing.get("refreshToken");
            if (existingRefresh != null && !existingRefresh.toString().isBlank()) {
                creds.put("refreshToken", existingRefresh);
            }
        }
        SecretCipher.EncryptedPayload encrypted = credentialService.encryptCredentials(creds);
        conn.setDisplayName("Microsoft 365 (" + statePayload.tenantId() + ")");
        conn.setScopes(writeJson(tokens.scopes()));
        conn.setCredentialsCiphertext(encrypted.ciphertextBase64());
        conn.setCredentialsIv(encrypted.ivBase64());
        conn.setCredentialsKeyVersion(encrypted.keyVersion());
        conn.setMetadataJson(writeJson(Map.of("tenantId", statePayload.tenantId())));
        conn.setStatus(ConnectorConnectionStatus.ACTIVE);
        conn.setTokenExpiresAt(tokens.expiresAt());
        conn.setLastRefreshedAt(Instant.now());
        conn.setLastError(null);
        return toConnectionResponse(connectionRepository.save(conn));
    }

    @Transactional
    public ConnectorDtos.ConnectionResponse completeGoogleOAuthCallback(String code, String state) {
        GoogleOAuthService.OAuthStatePayload statePayload = googleOAuthService.verifyAndConsumeState(state);
        GoogleOAuthService.OAuthTokenResult tokens = googleOAuthService.exchangeAuthorizationCode(code, statePayload.provider());

        ConnectorConnection conn = connectionRepository
                .findByUserIdAndProviderAndExternalAccountId(
                        statePayload.userId(), statePayload.provider(), tokens.externalAccountId())
                .orElseGet(() -> ConnectorConnection.builder()
                        .userId(statePayload.userId())
                        .provider(statePayload.provider())
                        .externalAccountId(tokens.externalAccountId())
                        .authType(ConnectorAuthType.OAUTH2)
                        .build());

        Map<String, Object> creds = new LinkedHashMap<>();
        creds.put("accessToken", tokens.accessToken());
        if (tokens.refreshToken() != null) {
            creds.put("refreshToken", tokens.refreshToken());
        } else if (conn.getId() != null) {
            Map<String, Object> existingCreds = credentialService.decryptCredentials(conn);
            Object existingRefreshToken = existingCreds.get("refreshToken");
            if (existingRefreshToken != null && !existingRefreshToken.toString().isBlank()) {
                creds.put("refreshToken", existingRefreshToken);
            }
        }
        SecretCipher.EncryptedPayload encrypted = credentialService.encryptCredentials(creds);

        conn.setDisplayName(tokens.email() != null ? tokens.email() : tokens.externalAccountId());
        conn.setScopes(writeJson(tokens.scopes()));
        conn.setCredentialsCiphertext(encrypted.ciphertextBase64());
        conn.setCredentialsIv(encrypted.ivBase64());
        conn.setCredentialsKeyVersion(encrypted.keyVersion());
        conn.setMetadataJson(writeJson(Map.of("email", Objects.toString(tokens.email(), ""))));
        conn.setStatus(ConnectorConnectionStatus.ACTIVE);
        conn.setTokenExpiresAt(tokens.expiresAt());
        conn.setLastRefreshedAt(Instant.now());
        conn.setLastError(null);

        return toConnectionResponse(connectionRepository.save(conn));
    }

    public Map<String, Object> executeGoogleOperation(
            Long userId,
            Long connectionId,
            String operation,
            Map<String, Object> parameters
    ) {
        return executeGoogleOperation(userId, connectionId, operation, parameters, null);
    }

    public Map<String, Object> executeGoogleOperation(
            Long userId,
            Long connectionId,
            String operation,
            Map<String, Object> parameters,
            Long executionId
    ) {
        ConnectorConnection connection = connectionRepository.findByIdAndUserId(connectionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector connection not found"));

        if (operation != null && operation.startsWith("SLACK_")) {
            return executeSlackOperation(userId, connection, operation, parameters, executionId);
        }

        if (operation != null && operation.startsWith("GITHUB_")) {
            return executeGitHubOperation(userId, connection, operation, parameters, executionId);
        }

        if (operation != null && (operation.startsWith("ONEDRIVE_") || operation.startsWith("EXCEL_"))) {
            return executeMicrosoftOperation(userId, connection, operation, parameters, executionId);
        }

        Map<String, Object> params = parameters != null ? parameters : Map.of();
        String auditProvider = null;
        if ("GMAIL_SEND_MESSAGE".equals(operation) || "GMAIL_REPLY_MESSAGE".equals(operation)) {
            if (connection.getProvider() != ConnectorProviderType.GMAIL) {
                throw new ConnectorValidationException("Connection " + connectionId + " is not a GMAIL connection");
            }
            verifyGmailSendScope(connection);
            verifyHumanApprovalForOutboundAction(userId, executionId, operation, connectionId, params);
            auditProvider = "GMAIL";
        } else if ("GOOGLE_SHEETS_CREATE_SPREADSHEET".equals(operation) || "GOOGLE_SHEETS_UPDATE_VALUES".equals(operation)) {
            if (connection.getProvider() != ConnectorProviderType.GOOGLE_SHEETS) {
                throw new ConnectorValidationException("Connection " + connectionId + " is not a GOOGLE_SHEETS connection");
            }
            if ("GOOGLE_SHEETS_CREATE_SPREADSHEET".equals(operation)) {
                if (Objects.toString(params.get("title"), "").trim().isBlank()) {
                    throw new ConnectorValidationException("title is required");
                }
            } else {
                if (Objects.toString(params.get("spreadsheetId"), "").trim().isBlank()
                        || Objects.toString(params.get("range"), "").trim().isBlank()) {
                    throw new ConnectorValidationException("spreadsheetId and range are required");
                }
            }
            verifyHumanApprovalForOutboundAction(userId, executionId, operation, connectionId, params);
            auditProvider = "GOOGLE_SHEETS";
        } else if ("GOOGLE_DRIVE_CREATE_TEXT_FILE".equals(operation)) {
            if (connection.getProvider() != ConnectorProviderType.GOOGLE_DRIVE) {
                throw new ConnectorValidationException("Connection " + connectionId + " is not a GOOGLE_DRIVE connection");
            }
            if (Objects.toString(params.get("name"), "").trim().isBlank()) {
                throw new ConnectorValidationException("name is required");
            }
            verifyHumanApprovalForOutboundAction(userId, executionId, operation, connectionId, params);
            auditProvider = "GOOGLE_DRIVE";
        }

        String accessToken = googleOAuthService.getValidAccessToken(connection);
        long startMs = System.currentTimeMillis();
        try {
            Map<String, Object> result = switch (operation) {
                case "GMAIL_LIST_MESSAGES" -> {
                    String query = Objects.toString(params.get("query"), "");
                    GmailConnectorHandler handler = (GmailConnectorHandler) handlers.get(ConnectorProviderType.GMAIL);
                    yield handler.listMessages(accessToken, query);
                }
                case "GMAIL_SEND_MESSAGE" -> {
                    GmailConnectorHandler handler = (GmailConnectorHandler) handlers.get(ConnectorProviderType.GMAIL);
                    yield handler.sendMessage(accessToken, params);
                }
                case "GMAIL_REPLY_MESSAGE" -> {
                    GmailConnectorHandler handler = (GmailConnectorHandler) handlers.get(ConnectorProviderType.GMAIL);
                    yield handler.replyToMessage(accessToken, params);
                }
                case "GOOGLE_SHEETS_CREATE_SPREADSHEET" -> {
                    String title = Objects.toString(params.get("title"), "").trim();
                    if (title.isBlank()) throw new ConnectorValidationException("title is required");
                    GoogleSheetsConnectorHandler handler = (GoogleSheetsConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_SHEETS);
                    yield handler.createSpreadsheet(title, accessToken);
                }
                case "GOOGLE_SHEETS_UPDATE_VALUES" -> {
                    String spreadsheetId = Objects.toString(params.get("spreadsheetId"), "").trim();
                    String range = Objects.toString(params.get("range"), "").trim();
                    if (spreadsheetId.isBlank() || range.isBlank()) throw new ConnectorValidationException("spreadsheetId and range are required");
                    List<List<Object>> values = params.get("values") instanceof List<?> rows
                            ? rows.stream()
                                    .map(row -> row instanceof List<?> r
                                            ? r.stream().map(Object::toString).map(value -> (Object) value).toList()
                                            : List.<Object>of())
                                    .toList()
                            : List.of();
                    GoogleSheetsConnectorHandler handler = (GoogleSheetsConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_SHEETS);
                    yield handler.updateValues(spreadsheetId, range, values, accessToken);
                }
                case "GOOGLE_SHEETS_READ_VALUES" -> {
                    String spreadsheetId = Objects.toString(params.get("spreadsheetId"), "").trim();
                    String range = Objects.toString(params.get("range"), "").trim();
                    if (spreadsheetId.isBlank() || range.isBlank()) throw new ConnectorValidationException("spreadsheetId and range are required");
                    GoogleSheetsConnectorHandler handler = (GoogleSheetsConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_SHEETS);
                    yield handler.readValues(spreadsheetId, range, accessToken);
                }
                case "GOOGLE_DRIVE_CREATE_TEXT_FILE" -> {
                    String name = Objects.toString(params.get("name"), "").trim();
                    String content = Objects.toString(params.get("content"), "");
                    if (name.isBlank()) throw new ConnectorValidationException("name is required");
                    GoogleDriveConnectorHandler handler = (GoogleDriveConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_DRIVE);
                    yield handler.createTextFile(name, content, accessToken);
                }
                case "GOOGLE_DRIVE_GET_METADATA" -> {
                    String fileId = Objects.toString(params.get("fileId"), "").trim();
                    if (fileId.isBlank()) throw new ConnectorValidationException("fileId is required");
                    GoogleDriveConnectorHandler handler = (GoogleDriveConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_DRIVE);
                    yield handler.getFileMetadata(fileId, accessToken);
                }
                case "GOOGLE_DRIVE_GET_CONTENT" -> {
                    String fileId = Objects.toString(params.get("fileId"), "").trim();
                    if (fileId.isBlank()) throw new ConnectorValidationException("fileId is required");
                    GoogleDriveConnectorHandler handler = (GoogleDriveConnectorHandler) handlers.get(ConnectorProviderType.GOOGLE_DRIVE);
                    yield handler.getFileContent(fileId, accessToken);
                }
                default -> throw new ConnectorValidationException("Unsupported Google connector operation: " + operation);
            };
            if (auditProvider != null) {
                recordConnectorAudit(executionId, auditProvider, operation, connectionId, params, "SUCCESS", System.currentTimeMillis() - startMs, null);
            }
            return result;
        } catch (RuntimeException ex) {
            if (auditProvider != null) {
                recordConnectorAudit(executionId, auditProvider, operation, connectionId, params, "FAILURE", System.currentTimeMillis() - startMs, ex.getMessage());
            }
            throw ex;
        }
    }

    private Map<String, Object> executeSlackOperation(
            Long userId,
            ConnectorConnection connection,
            String operation,
            Map<String, Object> parameters,
            Long executionId
    ) {
        if (connection.getProvider() != ConnectorProviderType.SLACK) {
            throw new ConnectorValidationException("Connection " + connection.getId() + " is not a SLACK connection");
        }
        if (connection.getStatus() != ConnectorConnectionStatus.ACTIVE) {
            throw new ConnectorUnauthorizedException("Slack connection is not active (" + connection.getStatus() + ")");
        }
        String requiredScope = "SLACK_ADD_REACTION".equals(operation) ? "reactions:write" : "chat:write";
        List<String> scopes = parseList(connection.getScopes());
        if (!scopes.contains(requiredScope)) {
            throw new ConnectorUnauthorizedException(
                    "SLACK connection lacks required '" + requiredScope + "' OAuth scope");
        }
        verifyHumanApprovalForOutboundAction(userId, executionId, operation, connection.getId(), parameters);

        Map<String, Object> creds = credentialService.decryptCredentials(connection);
        String botToken = Objects.toString(creds.get("botToken"), Objects.toString(creds.get("accessToken"), "")).trim();
        if (botToken.isBlank()) {
            throw new ConnectorUnauthorizedException("Slack connection is missing bot/access token");
        }
        SlackConnectorHandler handler = (SlackConnectorHandler) handlers.get(ConnectorProviderType.SLACK);
        Map<String, Object> params = parameters != null ? parameters : Map.of();
        long startMs = System.currentTimeMillis();
        try {
            Map<String, Object> result = switch (operation) {
                case "SLACK_POST_MESSAGE" -> handler.postMessage(botToken, params);
                case "SLACK_REPLY_MESSAGE" -> handler.replyMessage(botToken, params);
                case "SLACK_UPDATE_MESSAGE" -> handler.updateMessage(botToken, params);
                case "SLACK_ADD_REACTION" -> handler.addReaction(botToken, params);
                default -> throw new ConnectorValidationException("Unsupported Slack connector operation: " + operation);
            };
            recordConnectorAudit(executionId, "SLACK", operation, connection.getId(), params, "SUCCESS", System.currentTimeMillis() - startMs, null);
            return result;
        } catch (RuntimeException ex) {
            recordConnectorAudit(executionId, "SLACK", operation, connection.getId(), params, "FAILURE", System.currentTimeMillis() - startMs, ex.getMessage());
            throw ex;
        }
    }

    private Map<String, Object> executeGitHubOperation(
            Long userId,
            ConnectorConnection connection,
            String operation,
            Map<String, Object> parameters,
            Long executionId
    ) {
        if (connection.getProvider() != ConnectorProviderType.GITHUB) {
            throw new ConnectorValidationException("Connection " + connection.getId() + " is not a GITHUB connection");
        }
        if (connection.getStatus() != ConnectorConnectionStatus.ACTIVE) {
            throw new ConnectorUnauthorizedException("GitHub connection is not active (" + connection.getStatus() + ")");
        }
        verifyHumanApprovalForOutboundAction(userId, executionId, operation, connection.getId(), parameters);

        Map<String, Object> creds = credentialService.decryptCredentials(connection);
        String token = Objects.toString(creds.get("accessToken"), Objects.toString(creds.get("token"), "")).trim();
        if (token.isBlank()) {
            throw new ConnectorUnauthorizedException("GitHub connection is missing access token");
        }
        GitHubConnectorHandler handler = (GitHubConnectorHandler) handlers.get(ConnectorProviderType.GITHUB);
        Map<String, Object> params = parameters != null ? parameters : Map.of();
        long startMs = System.currentTimeMillis();
        try {
            Map<String, Object> result = switch (operation) {
                case "GITHUB_CREATE_ISSUE" -> handler.createIssue(token, params);
                case "GITHUB_COMMENT_ISSUE" -> handler.commentIssue(token, params);
                case "GITHUB_ADD_LABELS" -> handler.addLabels(token, params);
                case "GITHUB_CREATE_PULL_REQUEST_REVIEW" -> handler.createPullRequestReview(token, params);
                default -> throw new ConnectorValidationException("Unsupported GitHub connector operation: " + operation);
            };
            recordConnectorAudit(executionId, "GITHUB", operation, connection.getId(), params, "SUCCESS", System.currentTimeMillis() - startMs, null);
            return result;
        } catch (RuntimeException ex) {
            recordConnectorAudit(executionId, "GITHUB", operation, connection.getId(), params, "FAILURE", System.currentTimeMillis() - startMs, ex.getMessage());
            throw ex;
        }
    }

    private Map<String, Object> executeMicrosoftOperation(
            Long userId,
            ConnectorConnection connection,
            String operation,
            Map<String, Object> parameters,
            Long executionId
    ) {
        if (connection.getProvider() != ConnectorProviderType.MICROSOFT_ONEDRIVE) {
            throw new ConnectorValidationException("Connection " + connection.getId() + " is not a MICROSOFT_ONEDRIVE connection");
        }
        if (connection.getStatus() != ConnectorConnectionStatus.ACTIVE) {
            throw new ConnectorUnauthorizedException("Microsoft connection is not active (" + connection.getStatus() + ")");
        }
        boolean mutating = switch (operation) {
            case "ONEDRIVE_UPLOAD_FILE", "ONEDRIVE_CREATE_FOLDER",
                    "EXCEL_WRITE_RANGE", "EXCEL_APPEND_ROWS", "EXCEL_CREATE_WORKBOOK" -> true;
            default -> false;
        };
        List<String> scopes = parseList(connection.getScopes());
        boolean hasScope = mutating
                ? scopes.contains("Files.ReadWrite") || scopes.contains("Files.ReadWrite.All")
                : scopes.contains("Files.Read") || scopes.contains("Files.ReadWrite")
                        || scopes.contains("Files.Read.All") || scopes.contains("Files.ReadWrite.All");
        if (!hasScope) {
            throw new ConnectorUnauthorizedException(
                    "Microsoft connection lacks required " + (mutating ? "'Files.ReadWrite'" : "'Files.Read'") + " OAuth scope");
        }
        if (mutating) {
            verifyHumanApprovalForOutboundAction(userId, executionId, operation, connection.getId(), parameters);
        }
        if (microsoftOAuthService == null) {
            throw new IllegalStateException("MicrosoftOAuthService unavailable");
        }
        String accessToken = microsoftOAuthService.getValidAccessToken(connection);
        MicrosoftGraphConnectorHandler handler =
                (MicrosoftGraphConnectorHandler) handlers.get(ConnectorProviderType.MICROSOFT_ONEDRIVE);
        Map<String, Object> params = parameters != null ? parameters : Map.of();
        long startMs = System.currentTimeMillis();
        try {
            Map<String, Object> result = switch (operation) {
                case "ONEDRIVE_LIST_FILES" -> handler.listFiles(accessToken, params);
                case "ONEDRIVE_GET_FILE" -> handler.getFile(accessToken, params);
                case "ONEDRIVE_UPLOAD_FILE" -> handler.uploadFile(accessToken, params);
                case "ONEDRIVE_CREATE_FOLDER" -> handler.createFolder(accessToken, params);
                case "ONEDRIVE_SEARCH_FILES" -> handler.searchFiles(accessToken, params);
                case "EXCEL_LIST_WORKSHEETS" -> handler.listWorksheets(accessToken, params);
                case "EXCEL_READ_RANGE" -> handler.readRange(accessToken, params);
                case "EXCEL_WRITE_RANGE" -> handler.writeRange(accessToken, params);
                case "EXCEL_APPEND_ROWS" -> handler.appendRows(accessToken, params);
                case "EXCEL_CREATE_WORKBOOK" -> handler.createWorkbook(accessToken, params);
                default -> throw new ConnectorValidationException("Unsupported Microsoft connector operation: " + operation);
            };
            if (mutating) {
                recordConnectorAudit(executionId, "MICROSOFT_ONEDRIVE", operation, connection.getId(), params, "SUCCESS", System.currentTimeMillis() - startMs, null);
            }
            return result;
        } catch (RuntimeException ex) {
            if (mutating) {
                recordConnectorAudit(executionId, "MICROSOFT_ONEDRIVE", operation, connection.getId(), params, "FAILURE", System.currentTimeMillis() - startMs, ex.getMessage());
            }
            throw ex;
        }
    }

    private void verifyGmailSendScope(ConnectorConnection connection) {
        List<String> scopes = parseList(connection.getScopes());
        boolean allowed = scopes.stream().anyMatch(s ->
                "https://www.googleapis.com/auth/gmail.send".equals(s)
                        || "https://www.googleapis.com/auth/gmail.compose".equals(s)
                        || "https://mail.google.com/".equals(s));
        if (!allowed) {
            throw new ConnectorUnauthorizedException(
                    "GMAIL connection lacks required 'https://www.googleapis.com/auth/gmail.send' OAuth scope");
        }
    }

    public static String computeActionHash(String operation, Long connectionId, Map<String, Object> parameters) {
        try {
            TreeMap<String, Object> canonical = new TreeMap<>();
            if (parameters != null) {
                canonical.putAll(parameters);
            }
            String raw = operation + "|" + connectionId + "|" + JSON_MAPPER.writeValueAsString(canonical);
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(md.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute connector action hash", e);
        }
    }

    private void verifyHumanApprovalForOutboundAction(
            Long userId,
            Long executionId,
            String operation,
            Long connectionId,
            Map<String, Object> parameters
    ) {
        if (executionId == null) {
            throw new ConnectorConflictException(
                    operation + " requires executionId with an APPROVED human-in-the-loop approval");
        }
        if (humanWaitRepository == null) {
            throw new ConnectorConflictException(
                    "Human-in-the-loop approval repository unavailable; refusing " + operation);
        }
        String expectedHash = computeActionHash(operation, connectionId, parameters);
        List<com.orynx.orchestrator.hitl.HumanWait> approvals = humanWaitRepository
                .findByExecutionIdAndStatus(executionId, com.orynx.orchestrator.hitl.HumanWaitStatus.APPROVED)
                .stream()
                .filter(w -> w.getWaitType() == com.orynx.orchestrator.hitl.HumanWaitType.APPROVAL
                        && Objects.equals(w.getUserId(), userId))
                .toList();
        if (approvals.isEmpty()) {
            throw new ConnectorConflictException(
                    operation + " requires an APPROVED human-in-the-loop approval for execution " + executionId);
        }
        long nowMs = System.currentTimeMillis();
        for (com.orynx.orchestrator.hitl.HumanWait wait : approvals) {
            if (wait.getExpiresAt() != null && wait.getExpiresAt() < nowMs) {
                continue;
            }
            Map<String, Object> decision = new LinkedHashMap<>(parseMap(wait.getDecisionPayloadJson()));
            if (decision.get("consumedAt") != null) {
                continue;
            }
            Object approvedOp = decision.get("approvedOperation");
            Object approvedHash = decision.get("approvedActionHash");
            boolean hasOp = approvedOp != null && !String.valueOf(approvedOp).isBlank();
            boolean hasHash = approvedHash != null && !String.valueOf(approvedHash).isBlank();
            if (strictActionHashBinding && (!hasOp || !hasHash)) {
                continue;
            }
            if (approvedOp != null && !operation.equals(String.valueOf(approvedOp))) {
                continue;
            }
            if (approvedHash != null && !expectedHash.equals(String.valueOf(approvedHash))) {
                continue;
            }
            if (!hasOp || !hasHash) {
                log.warn("Accepted legacy HITL approval without full action-hash binding: waitId={}, executionId={}, operation={}, hasOp={}, hasHash={}",
                        wait.getId(), executionId, operation, hasOp, hasHash);
            }
            decision.put("consumedAt", nowMs);
            decision.put("consumedOperation", operation);
            decision.put("consumedActionHash", expectedHash);
            Long expectedVersion = wait.getVersion() != null ? wait.getVersion() : 0L;
            int updated = humanWaitRepository.consumeApprovedWaitAtomically(
                    wait.getId(), userId, expectedVersion, writeJson(decision), nowMs);
            if (updated == 1) {
                return;
            }
            throw new ConnectorConflictException(
                    "Approval " + wait.getId() + " has already been consumed or modified concurrently for " + operation);
        }
        throw new ConnectorConflictException(
                "Approval does not match requested operation/parameters for " + operation + " (execution " + executionId + ")");
    }

    private void recordConnectorAudit(
            Long executionId,
            String provider,
            String operation,
            Long connectionId,
            Map<String, Object> parameters,
            String outcome,
            long durationMs,
            String errorMessage
    ) {
        if (workflowEventRecorder == null || executionId == null) {
            return;
        }
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("provider", provider);
            metadata.put("operation", operation);
            metadata.put("connectionId", connectionId);
            metadata.put("actionHash", computeActionHash(operation, connectionId, parameters));
            metadata.put("durationMs", durationMs);
            if (errorMessage != null && !errorMessage.isBlank()) {
                metadata.put("error", errorMessage.length() > 300 ? errorMessage.substring(0, 300) : errorMessage);
            }
            workflowEventRecorder.record(
                    com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                            .executionId(executionId)
                            .eventType("CONNECTOR_ACTION_" + outcome)
                            .eventCategory("CONNECTOR")
                            .sourceService("orchestrator-service")
                            .actorType("CONNECTOR")
                            .outcome(outcome)
                            .message(provider + " " + operation + " -> " + outcome + " (" + durationMs + "ms)")
                            .metadata(metadata)
                            .build()
            );
        } catch (Exception ex) {
            log.warn("Failed to record connector audit event for {} {}: {}", provider, operation, ex.getMessage());
        }
    }

    @Transactional
    public void deleteConnection(Long userId, Long connectionId) {
        ConnectorConnection conn = connectionRepository.findByIdAndUserId(connectionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector connection not found: " + connectionId));
        googleOAuthService.revokeConnectionTokens(conn);
        subscriptionRepository.deleteByConnectionIdAndUserId(connectionId, userId);
        connectionRepository.delete(conn);
    }

    public List<ConnectorDtos.SubscriptionResponse> listSubscriptions(
            Long userId,
            ConnectorProviderType provider,
            Long workflowId,
            Long connectionId
    ) {
        List<ConnectorSubscription> rows;
        if (workflowId != null) {
            rows = subscriptionRepository.findByUserIdAndWorkflowIdOrderByCreatedAtDescIdDesc(userId, workflowId);
        } else if (connectionId != null) {
            rows = subscriptionRepository.findByUserIdAndConnectionIdOrderByCreatedAtDescIdDesc(userId, connectionId);
        } else if (provider != null) {
            rows = subscriptionRepository.findByUserIdAndProviderOrderByCreatedAtDescIdDesc(userId, provider);
        } else {
            rows = subscriptionRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId);
        }
        return rows.stream().map(s -> toSubscriptionResponse(s, null)).toList();
    }

    @Transactional
    public ConnectorDtos.SubscriptionResponse createSubscription(Long userId, ConnectorDtos.CreateSubscriptionRequest req) {
        ConnectorConnection conn = connectionRepository.findByIdAndUserId(req.connectionId(), userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector connection not found: " + req.connectionId()));
        workflowRepository.findByIdAndUserId(req.workflowId(), userId)
                .orElseThrow(() -> new WorkflowNotFoundException("Workflow not found: " + req.workflowId()));

        ConnectorProviderHandler handler = requireHandler(conn.getProvider());
        Map<String, Object> config = req.config() != null ? req.config() : Map.of();
        handler.validateEventAndConfig(req.eventType(), config);

        String plainSecret = null;
        String secretCiphertext = null;
        String secretIv = null;
        Integer secretKeyVersion = null;
        if (handler.deliveryMode() == ConnectorProviderHandler.DeliveryMode.WEBHOOK) {
            plainSecret = (req.signingSecret() != null && !req.signingSecret().isBlank())
                    ? req.signingSecret().trim()
                    : resolveConnectionSigningSecret(conn).orElseGet(credentialService::generateSigningSecretHex);
            SecretCipher.EncryptedPayload enc = credentialService.encryptSecret(plainSecret);
            secretCiphertext = enc.ciphertextBase64();
            secretIv = enc.ivBase64();
            secretKeyVersion = enc.keyVersion();
        }

        int pollInterval = req.pollIntervalSeconds() != null ? Math.max(15, req.pollIntervalSeconds()) : 60;
        ConnectorSubscription sub = ConnectorSubscription.builder()
                .userId(userId)
                .connectionId(conn.getId())
                .workflowId(req.workflowId())
                .provider(conn.getProvider())
                .subscriptionKey(credentialService.generateSubscriptionKey())
                .eventType(req.eventType().trim())
                .configJson(writeJson(config))
                .signingSecretCiphertext(secretCiphertext)
                .signingSecretIv(secretIv)
                .signingSecretKeyVersion(secretKeyVersion)
                .pollCursorJson("{}")
                .pollIntervalSeconds(pollInterval)
                .nextPollAt(handler.deliveryMode() == ConnectorProviderHandler.DeliveryMode.POLLING ? Instant.now() : null)
                .enabled(true)
                .status(ConnectorSubscriptionStatus.ACTIVE)
                .build();

        ConnectorSubscription saved = subscriptionRepository.save(sub);
        return toSubscriptionResponse(saved, plainSecret);
    }

    @Transactional
    public ConnectorDtos.SubscriptionResponse updateSubscription(
            Long userId,
            Long subscriptionId,
            ConnectorDtos.UpdateSubscriptionRequest req
    ) {
        if (req.workflowId() == null && req.eventType() == null && req.config() == null && req.pollIntervalSeconds() == null) {
            throw new ConnectorValidationException("At least one updatable field is required");
        }
        ConnectorSubscription sub = subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        ConnectorProviderHandler handler = requireHandler(sub.getProvider());

        if (req.workflowId() != null) {
            workflowRepository.findByIdAndUserId(req.workflowId(), userId)
                    .orElseThrow(() -> new WorkflowNotFoundException("Workflow not found: " + req.workflowId()));
            sub.setWorkflowId(req.workflowId());
        }
        String nextEventType = req.eventType() != null ? req.eventType().trim() : sub.getEventType();
        Map<String, Object> nextConfig = req.config() != null ? req.config() : parseMap(sub.getConfigJson());
        handler.validateEventAndConfig(nextEventType, nextConfig);
        sub.setEventType(nextEventType);
        sub.setConfigJson(writeJson(nextConfig));

        if (req.pollIntervalSeconds() != null) {
            sub.setPollIntervalSeconds(Math.max(15, req.pollIntervalSeconds()));
        }
        return toSubscriptionResponse(subscriptionRepository.save(sub), null);
    }

    @Transactional
    public ConnectorDtos.SubscriptionResponse setSubscriptionEnabled(Long userId, Long subscriptionId, boolean enabled) {
        ConnectorSubscription sub = subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        sub.setEnabled(enabled);
        sub.setStatus(enabled ? ConnectorSubscriptionStatus.ACTIVE : ConnectorSubscriptionStatus.DISABLED);
        return toSubscriptionResponse(subscriptionRepository.save(sub), null);
    }

    @Transactional
    public ConnectorDtos.SubscriptionResponse rotateSubscriptionSecret(Long userId, Long subscriptionId) {
        ConnectorSubscription sub = subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        ConnectorProviderHandler handler = requireHandler(sub.getProvider());
        if (handler.deliveryMode() != ConnectorProviderHandler.DeliveryMode.WEBHOOK) {
            throw new ConnectorValidationException("Secret rotation only applies to webhook-based connectors");
        }
        String newSecret = credentialService.generateSigningSecretHex();
        SecretCipher.EncryptedPayload enc = credentialService.encryptSecret(newSecret);
        sub.setSigningSecretCiphertext(enc.ciphertextBase64());
        sub.setSigningSecretIv(enc.ivBase64());
        sub.setSigningSecretKeyVersion(enc.keyVersion());
        return toSubscriptionResponse(subscriptionRepository.save(sub), newSecret);
    }

    @Transactional
    public void deleteSubscription(Long userId, Long subscriptionId) {
        ConnectorSubscription sub = subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        subscriptionRepository.delete(sub);
    }

    @Transactional(readOnly = true)
    public ConnectorDtos.TestSubscriptionResponse testSubscription(
            Long userId,
            Long subscriptionId,
            ConnectorDtos.TestSubscriptionRequest req
    ) {
        ConnectorSubscription sub = subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        ConnectorProviderHandler handler = requireHandler(sub.getProvider());
        List<String> issues = new ArrayList<>();
        try {
            handler.validateEventAndConfig(sub.getEventType(), parseMap(sub.getConfigJson()));
        } catch (ConnectorValidationException ex) {
            issues.add(ex.getMessage());
        }
        Map<String, Object> overrides = req != null ? req.sampleOverrides() : null;
        Map<String, Object> payload = handler.buildTestPayload(sub, overrides);
        return new ConnectorDtos.TestSubscriptionResponse(
                issues.isEmpty(),
                sub.getProvider(),
                sub.getEventType(),
                payload,
                issues
        );
    }

    @Transactional(readOnly = true)
    public Page<ConnectorDtos.DeliveryResponse> getDeliveries(Long userId, Long subscriptionId, Pageable pageable) {
        subscriptionRepository.findByIdAndUserId(subscriptionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found: " + subscriptionId));
        return deliveryRepository.findBySubscriptionIdAndUserIdOrderByReceivedAtDescIdDesc(subscriptionId, userId, pageable)
                .map(this::toDeliveryResponse);
    }

    public ConnectorProviderHandler.WebhookHandleResult processWebhookIngress(
            ConnectorProviderType expectedProvider,
            String subscriptionKey,
            Map<String, String> headers,
            byte[] rawBody
    ) {
        ConnectorSubscription sub = subscriptionRepository.findBySubscriptionKey(subscriptionKey)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector subscription not found"));
        if (sub.getProvider() != expectedProvider) {
            throw new ConnectorNotFoundException("Connector subscription provider mismatch");
        }
        if (!sub.isEnabled() || sub.getStatus() == ConnectorSubscriptionStatus.DISABLED) {
            throw new ConnectorValidationException("Connector subscription is disabled");
        }

        ConnectorProviderHandler handler = requireHandler(expectedProvider);
        String signingSecret = credentialService.decryptSigningSecret(sub);
        ConnectorProviderHandler.WebhookHandleResult handled = handler.handleWebhook(sub, signingSecret, headers, rawBody);
        if (handled.challengeResponse() || !handled.accepted() || handled.normalizedEvent() == null) {
            return handled;
        }

        ConnectorProviderHandler.NormalizedEvent event = handled.normalizedEvent();
        String payloadJson = writeJson(event.normalizedPayload());
        ConnectorDelivery delivery = ConnectorDelivery.builder()
                .subscriptionId(sub.getId())
                .userId(sub.getUserId())
                .provider(sub.getProvider())
                .eventType(event.eventType())
                .externalEventId(event.externalEventId())
                .status(ConnectorDeliveryStatus.ACCEPTED)
                .normalizedPayloadJson(payloadJson)
                .maxAttempts(5)
                .nextAttemptAt(Instant.now())
                .build();

        Long deliveryId;
        try {
            deliveryId = deliveryRepository.saveAndFlush(delivery).getId();
        } catch (DataIntegrityViolationException duplicate) {
            ConnectorDelivery existing = deliveryRepository
                    .findBySubscriptionIdAndExternalEventId(sub.getId(), event.externalEventId())
                    .orElse(null);
            Long existingExecId = existing != null ? existing.getExecutionId() : null;
            return new ConnectorProviderHandler.WebhookHandleResult(
                    false,
                    existingExecId != null ? String.valueOf(existingExecId) : null,
                    false,
                    "DUPLICATE",
                    event
            );
        }

        ConnectorDeliveryDispatcher.DispatchOutcome outcome = deliveryDispatcher.dispatchById(deliveryId);
        if (outcome.terminalException() != null) {
            throw outcome.terminalException();
        }
        String execRef = outcome.executionId() != null ? String.valueOf(outcome.executionId()) : null;
        return new ConnectorProviderHandler.WebhookHandleResult(false, execRef, true, outcome.status().name(), event);
    }

    private Optional<String> resolveConnectionSigningSecret(ConnectorConnection conn) {
        Map<String, Object> creds = credentialService.decryptCredentials(conn);
        Object secret = creds.get("signingSecret");
        if (secret != null && !String.valueOf(secret).isBlank()) {
            return Optional.of(String.valueOf(secret).trim());
        }
        return Optional.empty();
    }

    private ConnectorProviderHandler requireHandler(ConnectorProviderType provider) {
        ConnectorProviderHandler handler = handlers.get(provider);
        if (handler == null) {
            throw new ConnectorValidationException("Unsupported connector provider: " + provider);
        }
        return handler;
    }

    private ConnectorDtos.ConnectionResponse toConnectionResponse(ConnectorConnection c) {
        return new ConnectorDtos.ConnectionResponse(
                c.getId(),
                c.getUserId(),
                c.getProvider(),
                c.getDisplayName(),
                c.getExternalAccountId(),
                c.getAuthType(),
                parseList(c.getScopes()),
                parseMap(c.getMetadataJson()),
                c.getStatus(),
                c.getTokenExpiresAt(),
                c.getLastRefreshedAt(),
                c.getLastError(),
                c.getCreatedAt(),
                c.getUpdatedAt()
        );
    }

    private ConnectorDtos.SubscriptionResponse toSubscriptionResponse(ConnectorSubscription s, String oneTimeSecret) {
        String ingressPath = null;
        if (s.getProvider() == ConnectorProviderType.GITHUB) {
            ingressPath = "/api/v1/connectors/ingress/github/" + s.getSubscriptionKey();
        } else if (s.getProvider() == ConnectorProviderType.SLACK) {
            ingressPath = "/api/v1/connectors/ingress/slack/" + s.getSubscriptionKey();
        }
        return new ConnectorDtos.SubscriptionResponse(
                s.getId(),
                s.getUserId(),
                s.getConnectionId(),
                s.getWorkflowId(),
                s.getProvider(),
                s.getSubscriptionKey(),
                s.getEventType(),
                parseMap(s.getConfigJson()),
                ingressPath,
                s.getPollIntervalSeconds(),
                s.getNextPollAt(),
                s.isEnabled(),
                s.getStatus(),
                s.getLastError(),
                s.getCreatedAt(),
                s.getUpdatedAt(),
                oneTimeSecret
        );
    }

    private ConnectorDtos.DeliveryResponse toDeliveryResponse(ConnectorDelivery d) {
        return new ConnectorDtos.DeliveryResponse(
                d.getId(),
                d.getSubscriptionId(),
                d.getProvider(),
                d.getEventType(),
                d.getExternalEventId(),
                d.getStatus(),
                d.getExecutionId(),
                d.getAttemptCount(),
                d.getMaxAttempts(),
                d.getNextAttemptAt(),
                d.getFailureReason(),
                d.getReceivedAt(),
                d.getDispatchedAt()
        );
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON_MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> parseList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return JSON_MAPPER.readValue(json, LIST_TYPE);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String writeJson(Object obj) {
        try {
            return JSON_MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }
}
