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
        // Architecture compatibility slot for Microsoft Excel / OneDrive (explicitly not advertised as live)
        list.add(new ConnectorDtos.ProviderDescriptorResponse(
                "MICROSOFT_ONEDRIVE",
                "Microsoft Excel / OneDrive",
                "COMPATIBLE_NOT_IMPLEMENTED",
                "POLLING",
                List.of("OAUTH2"),
                List.of(),
                "Shared connector architecture ready; deferred until initial 5 connectors are verified"
        ));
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
    public ConnectorDtos.ConnectionResponse completeGoogleOAuthCallback(String code, String state) {
        GoogleOAuthService.OAuthStatePayload statePayload = googleOAuthService.verifyState(state);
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
        ConnectorConnection connection = connectionRepository.findByIdAndUserId(connectionId, userId)
                .orElseThrow(() -> new ConnectorNotFoundException("Connector connection not found"));
        String accessToken = googleOAuthService.getValidAccessToken(connection);
        Map<String, Object> params = parameters != null ? parameters : Map.of();

        return switch (operation) {
            case "GMAIL_LIST_MESSAGES" -> {
                String query = Objects.toString(params.get("query"), "");
                GmailConnectorHandler handler = (GmailConnectorHandler) handlers.get(ConnectorProviderType.GMAIL);
                yield handler.listMessages(accessToken, query);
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
