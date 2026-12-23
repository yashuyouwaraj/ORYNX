package com.orynx.orchestrator.httptrigger;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.secrets.SecretCipher;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

@Service
@Slf4j
public class HttpSyncTriggerService {

    public static final String TRIGGER_SOURCE = "HTTP_SYNC";
    public static final String HEADER_API_KEY = "x-trigger-key";
    public static final String HEADER_IDEMPOTENCY_KEY = "idempotency-key";
    public static final String HEADER_CORRELATION_ID = "x-correlation-id";
    private static final Pattern KEY_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{2,63}$");
    private static final Set<String> BLOCKED_RESPONSE_HEADERS = Set.of(
            "set-cookie", "authorization", "host", "content-length", "transfer-encoding",
            "connection", "access-control-allow-origin", "access-control-allow-credentials"
    );
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final HttpSyncTriggerRepository triggerRepository;
    private final WorkflowService workflowService;
    private final WorkflowExecutionRepository executionRepository;
    private final WorkflowExecutionTaskRepository executionTaskRepository;
    private final SecretCipher secretCipher;
    private final OrchestratorJwtService jwtService;
    private final HttpTriggerExecutionWaiter executionWaiter;
    private final ConcurrentHashMap<Long, AtomicInteger> perTriggerInFlight = new ConcurrentHashMap<>();

    public HttpSyncTriggerService(
            HttpSyncTriggerRepository triggerRepository,
            WorkflowService workflowService,
            WorkflowExecutionRepository executionRepository,
            WorkflowExecutionTaskRepository executionTaskRepository,
            SecretCipher secretCipher,
            OrchestratorJwtService jwtService,
            HttpTriggerExecutionWaiter executionWaiter
    ) {
        this.triggerRepository = triggerRepository;
        this.workflowService = workflowService;
        this.executionRepository = executionRepository;
        this.executionTaskRepository = executionTaskRepository;
        this.secretCipher = secretCipher;
        this.jwtService = jwtService;
        this.executionWaiter = executionWaiter;
    }

    @Transactional
    public HttpSyncTriggerDtos.HttpTriggerResponse register(HttpSyncTriggerDtos.CreateHttpTriggerRequest req) {
        Long userId = requireUserId();
        if (req == null || req.workflowId() == null) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "workflowId is required");
        }
        workflowService.getWorkflow(req.workflowId(), userId);

        String triggerKey = normalizeAndValidateKey(req.triggerKey());
        if (triggerRepository.existsByTriggerKey(triggerKey)) {
            throw new HttpTriggerException(HttpStatus.CONFLICT, "HTTP trigger key '" + triggerKey + "' is already registered");
        }
        String name = requireNonBlank(req.name(), "name", 120);
        HttpSyncTrigger.HttpTriggerMethod method = req.httpMethod() != null ? req.httpMethod() : HttpSyncTrigger.HttpTriggerMethod.POST;
        HttpSyncTrigger.AuthMode authMode = req.authMode() != null ? req.authMode() : HttpSyncTrigger.AuthMode.JWT;
        int responseStatus = req.responseStatus() != null ? req.responseStatus() : 200;
        int timeoutMs = req.responseTimeoutMs() != null ? req.responseTimeoutMs() : 15000;
        int maxConcurrent = req.maxConcurrent() != null ? req.maxConcurrent() : 10;
        validateBounds(responseStatus, timeoutMs, maxConcurrent);
        Map<String, String> safeHeaders = sanitizeResponseHeaders(req.responseHeaders());

        String plainApiKey = null;
        SecretCipher.EncryptedPayload encrypted = null;
        if (authMode == HttpSyncTrigger.AuthMode.API_KEY) {
            plainApiKey = (req.apiKey() != null && !req.apiKey().isBlank()) ? req.apiKey().trim() : generateApiKey();
            if (plainApiKey.length() < 16) {
                throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "apiKey must be at least 16 characters");
            }
            encrypted = secretCipher.encrypt(plainApiKey);
        }

        long now = System.currentTimeMillis();
        HttpSyncTrigger entity = HttpSyncTrigger.builder()
                .userId(userId)
                .workflowId(req.workflowId())
                .triggerKey(triggerKey)
                .name(name)
                .httpMethod(method)
                .authMode(authMode)
                .encryptedApiKey(encrypted != null ? encrypted.ciphertextBase64() : null)
                .apiKeyIv(encrypted != null ? encrypted.ivBase64() : null)
                .apiKeyKeyVersion(encrypted != null ? encrypted.keyVersion() : null)
                .responseStatus(responseStatus)
                .responseTimeoutMs(timeoutMs)
                .maxConcurrent(maxConcurrent)
                .responseHeadersJson(writeJson(safeHeaders))
                .responseFieldPath(trimOrNull(req.responseFieldPath(), 128))
                .requiredFieldsJson(writeJson(req.requiredFields() != null ? req.requiredFields() : List.of()))
                .enabled(true)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            return toResponse(triggerRepository.saveAndFlush(entity), plainApiKey);
        } catch (DataIntegrityViolationException ex) {
            throw new HttpTriggerException(HttpStatus.CONFLICT, "HTTP trigger key '" + triggerKey + "' is already registered");
        }
    }

    @Transactional(readOnly = true)
    public Page<HttpSyncTriggerDtos.HttpTriggerResponse> list(Long workflowId, Pageable pageable) {
        Long userId = requireUserId();
        Pageable bounded = PageRequest.of(
                Math.max(0, pageable.getPageNumber()),
                Math.min(100, Math.max(1, pageable.getPageSize())),
                pageable.getSort().isSorted() ? pageable.getSort() : Sort.by(Sort.Direction.DESC, "id")
        );
        Page<HttpSyncTrigger> page = workflowId != null
                ? triggerRepository.findByWorkflowIdAndUserId(workflowId, userId, bounded)
                : triggerRepository.findByUserId(userId, bounded);
        return page.map(t -> toResponse(t, null));
    }

    @Transactional(readOnly = true)
    public HttpSyncTriggerDtos.HttpTriggerResponse get(Long triggerId) {
        return toResponse(requireOwned(triggerId), null);
    }

    @Transactional
    public HttpSyncTriggerDtos.HttpTriggerResponse update(Long triggerId, HttpSyncTriggerDtos.UpdateHttpTriggerRequest req) {
        HttpSyncTrigger entity = requireOwned(triggerId);
        if (req.name() != null) {
            entity.setName(requireNonBlank(req.name(), "name", 120));
        }
        if (req.httpMethod() != null) {
            entity.setHttpMethod(req.httpMethod());
        }
        if (req.authMode() != null && req.authMode() != entity.getAuthMode()) {
            entity.setAuthMode(req.authMode());
            if (req.authMode() == HttpSyncTrigger.AuthMode.API_KEY && entity.getEncryptedApiKey() == null) {
                String generated = generateApiKey();
                SecretCipher.EncryptedPayload enc = secretCipher.encrypt(generated);
                entity.setEncryptedApiKey(enc.ciphertextBase64());
                entity.setApiKeyIv(enc.ivBase64());
                entity.setApiKeyKeyVersion(enc.keyVersion());
                entity.setUpdatedAt(System.currentTimeMillis());
                return toResponse(triggerRepository.save(entity), generated);
            }
        }
        int status = req.responseStatus() != null ? req.responseStatus() : entity.getResponseStatus();
        int timeout = req.responseTimeoutMs() != null ? req.responseTimeoutMs() : entity.getResponseTimeoutMs();
        int maxConc = req.maxConcurrent() != null ? req.maxConcurrent() : entity.getMaxConcurrent();
        validateBounds(status, timeout, maxConc);
        entity.setResponseStatus(status);
        entity.setResponseTimeoutMs(timeout);
        entity.setMaxConcurrent(maxConc);
        if (req.responseHeaders() != null) {
            entity.setResponseHeadersJson(writeJson(sanitizeResponseHeaders(req.responseHeaders())));
        }
        if (req.responseFieldPath() != null) {
            entity.setResponseFieldPath(trimOrNull(req.responseFieldPath(), 128));
        }
        if (req.requiredFields() != null) {
            entity.setRequiredFieldsJson(writeJson(req.requiredFields()));
        }
        entity.setUpdatedAt(System.currentTimeMillis());
        return toResponse(triggerRepository.save(entity), null);
    }

    @Transactional
    public HttpSyncTriggerDtos.HttpTriggerResponse setEnabled(Long triggerId, boolean enabled) {
        HttpSyncTrigger entity = requireOwned(triggerId);
        entity.setEnabled(enabled);
        entity.setUpdatedAt(System.currentTimeMillis());
        return toResponse(triggerRepository.save(entity), null);
    }

    @Transactional
    public HttpSyncTriggerDtos.HttpTriggerResponse rotateApiKey(Long triggerId) {
        HttpSyncTrigger entity = requireOwned(triggerId);
        if (entity.getAuthMode() != HttpSyncTrigger.AuthMode.API_KEY) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "rotate-key applies only to API_KEY triggers");
        }
        String fresh = generateApiKey();
        SecretCipher.EncryptedPayload enc = secretCipher.encrypt(fresh);
        entity.setEncryptedApiKey(enc.ciphertextBase64());
        entity.setApiKeyIv(enc.ivBase64());
        entity.setApiKeyKeyVersion(enc.keyVersion());
        entity.setUpdatedAt(System.currentTimeMillis());
        return toResponse(triggerRepository.save(entity), fresh);
    }

    @Transactional
    public void delete(Long triggerId) {
        HttpSyncTrigger entity = requireOwned(triggerId);
        triggerRepository.delete(entity);
        perTriggerInFlight.remove(triggerId);
    }

    /**
     * Intentionally NOT @Transactional: must never hold a DB transaction open while waiting
     * for execution completion.
     */
    public ResponseEntity<Map<String, Object>> invoke(
            String triggerKey,
            String httpMethod,
            Map<String, String> headers,
            Map<String, String> queryParams,
            byte[] rawBody
    ) {
        HttpSyncTrigger trigger = triggerRepository.findByTriggerKey(triggerKey)
                .orElseThrow(() -> new HttpTriggerException(HttpStatus.NOT_FOUND, "HTTP trigger not found"));

        authenticateCaller(trigger, headers);

        if (!trigger.isEnabled()) {
            throw new HttpTriggerException(HttpStatus.SERVICE_UNAVAILABLE, "HTTP trigger is disabled");
        }
        if (!trigger.getHttpMethod().name().equalsIgnoreCase(httpMethod)) {
            throw new HttpTriggerException(
                    HttpStatus.METHOD_NOT_ALLOWED,
                    "Method " + httpMethod + " not allowed; expected " + trigger.getHttpMethod().name()
            );
        }

        Map<String, Object> bodyMap = parseJsonBody(rawBody);
        validateRequiredFields(trigger, bodyMap);

        String correlationId = nonBlank(headers.get(HEADER_CORRELATION_ID), UUID.randomUUID().toString());
        String rawIdempKey = trimOrNull(headers.get(HEADER_IDEMPOTENCY_KEY), 128);
        String scopedIdempKey = rawIdempKey != null
                ? "http-sync:" + trigger.getId() + ":" + rawIdempKey
                : null;

        AtomicInteger counter = perTriggerInFlight.computeIfAbsent(trigger.getId(), ignored -> new AtomicInteger(0));
        if (counter.incrementAndGet() > trigger.getMaxConcurrent()) {
            counter.decrementAndGet();
            throw new HttpTriggerException(HttpStatus.TOO_MANY_REQUESTS, "Trigger concurrency limit exceeded");
        }

        Long executionId = null;
        try {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("body", bodyMap);
            input.put("query", queryParams != null ? queryParams : Map.of());
            input.put("headers", redactSensitiveHeaders(headers));
            input.put("_trigger", Map.of(
                    "source", TRIGGER_SOURCE,
                    "triggerId", trigger.getId(),
                    "triggerKey", trigger.getTriggerKey(),
                    "correlationId", correlationId,
                    "httpMethod", httpMethod.toUpperCase(Locale.ROOT)
            ));

            StartWorkflowExecutionRequest startReq = new StartWorkflowExecutionRequest();
            startReq.setInput(input);

            WorkflowExecutionResponse started = workflowService.startTriggeredExecution(
                    trigger.getWorkflowId(),
                    startReq,
                    trigger.getUserId(),
                    false,
                    scopedIdempKey,
                    TRIGGER_SOURCE
            );
            executionId = started.getId();

            HttpHeaders responseHeaders = buildResponseHeaders(trigger, executionId, correlationId);

            // Fast path: idempotent replay of an already-terminal execution.
            WorkflowStatus currentStatus = readExecutionStatus(executionId);
            if (isTerminal(currentStatus)) {
                return buildTerminalResponse(trigger, executionId, correlationId, currentStatus, responseHeaders);
            }

            CompletableFuture<HttpTriggerExecutionWaiter.CompletionSignal> waiter = executionWaiter.register(executionId);
            if (waiter == null) {
                throw new HttpTriggerException(HttpStatus.SERVICE_UNAVAILABLE, "Synchronous trigger waiter capacity reached");
            }

            // Close race where completion committed right before register().
            WorkflowStatus afterRegister = readExecutionStatus(executionId);
            if (isTerminal(afterRegister)) {
                executionWaiter.unregister(executionId);
                return buildTerminalResponse(trigger, executionId, correlationId, afterRegister, responseHeaders);
            }

            try {
                HttpTriggerExecutionWaiter.CompletionSignal signal =
                        waiter.get(trigger.getResponseTimeoutMs(), TimeUnit.MILLISECONDS);
                return buildTerminalResponse(trigger, executionId, correlationId, signal.status(), responseHeaders);
            } catch (TimeoutException te) {
                executionWaiter.unregister(executionId);
                Map<String, Object> timeoutBody = new LinkedHashMap<>();
                timeoutBody.put("status", "TIMEOUT");
                timeoutBody.put("executionId", executionId);
                timeoutBody.put("correlationId", correlationId);
                timeoutBody.put("workflowId", trigger.getWorkflowId());
                timeoutBody.put("message", "Workflow execution did not complete within responseTimeoutMs (" + trigger.getResponseTimeoutMs() + "ms). Execution continues in background.");
                return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                        .headers(responseHeaders)
                        .body(timeoutBody);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                executionWaiter.unregister(executionId);
                throw new HttpTriggerException(HttpStatus.SERVICE_UNAVAILABLE, "Interrupted waiting for workflow execution");
            } catch (Exception ex) {
                executionWaiter.unregister(executionId);
                throw new HttpTriggerException(HttpStatus.INTERNAL_SERVER_ERROR, "Error waiting for workflow execution: " + ex.getMessage());
            }
        } finally {
            counter.decrementAndGet();
        }
    }

    private void authenticateCaller(HttpSyncTrigger trigger, Map<String, String> headers) {
        if (trigger.getAuthMode() == HttpSyncTrigger.AuthMode.JWT) {
            String auth = headers.get("authorization");
            if (auth == null || !auth.startsWith("Bearer ")) {
                throw new HttpTriggerException(HttpStatus.UNAUTHORIZED, "Missing Bearer JWT for HTTP trigger");
            }
            try {
                Claims claims = jwtService.parseAndValidateToken(auth.substring(7).trim());
                Object userIdClaim = claims.get("userId");
                if (userIdClaim == null) {
                    throw new HttpTriggerException(HttpStatus.UNAUTHORIZED, "Token missing userId claim");
                }
                long callerUserId = userIdClaim instanceof Number n ? n.longValue() : Long.parseLong(userIdClaim.toString());
                if (callerUserId != trigger.getUserId()) {
                    throw new HttpTriggerException(HttpStatus.FORBIDDEN, "Caller is not authorized for this HTTP trigger");
                }
            } catch (HttpTriggerException e) {
                throw e;
            } catch (JwtException | IllegalArgumentException ex) {
                throw new HttpTriggerException(HttpStatus.UNAUTHORIZED, "Invalid or expired JWT");
            }
            return;
        }

        // API_KEY mode: constant-time comparison, header only (never URL)
        String providedKey = headers.get(HEADER_API_KEY);
        if (providedKey == null || providedKey.isBlank() || trigger.getEncryptedApiKey() == null) {
            throw new HttpTriggerException(HttpStatus.UNAUTHORIZED, "Missing or invalid X-Trigger-Key header");
        }
        String expectedKey = secretCipher.decrypt(
                trigger.getEncryptedApiKey(),
                trigger.getApiKeyIv(),
                trigger.getApiKeyKeyVersion() != null ? trigger.getApiKeyKeyVersion() : 1
        );
        boolean ok = MessageDigest.isEqual(
                expectedKey.getBytes(StandardCharsets.UTF_8),
                providedKey.trim().getBytes(StandardCharsets.UTF_8)
        );
        if (!ok) {
            throw new HttpTriggerException(HttpStatus.UNAUTHORIZED, "Invalid X-Trigger-Key header");
        }
    }

    private ResponseEntity<Map<String, Object>> buildTerminalResponse(
            HttpSyncTrigger trigger,
            Long executionId,
            String correlationId,
            WorkflowStatus status,
            HttpHeaders responseHeaders
    ) {
        Map<String, Object> outputs = loadExecutionOutputs(executionId);
        if (status == WorkflowStatus.COMPLETED) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", status.name());
            body.put("executionId", executionId);
            body.put("correlationId", correlationId);
            body.put("workflowId", trigger.getWorkflowId());
            Object result = extractFieldPath(outputs, trigger.getResponseFieldPath());
            body.put("output", result != null ? result : outputs);
            return ResponseEntity.status(trigger.getResponseStatus())
                    .headers(responseHeaders)
                    .body(body);
        }

        Map<String, Object> errBody = new LinkedHashMap<>();
        errBody.put("status", status != null ? status.name() : "FAILED");
        errBody.put("executionId", executionId);
        errBody.put("correlationId", correlationId);
        errBody.put("workflowId", trigger.getWorkflowId());
        errBody.put("error", "Workflow execution finished with status " + (status != null ? status.name() : "FAILED"));
        errBody.put("outputs", outputs);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .headers(responseHeaders)
                .body(errBody);
    }

    private Map<String, Object> loadExecutionOutputs(Long executionId) {
        List<WorkflowExecutionTask> tasks = executionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(executionId);
        Map<String, Object> outputs = new LinkedHashMap<>();
        for (WorkflowExecutionTask task : tasks) {
            String key = task.getTaskKey() != null && !task.getTaskKey().isBlank()
                    ? task.getTaskKey()
                    : String.valueOf(task.getExecutionOrder());
            if (task.getOutputJson() != null && !task.getOutputJson().isBlank()) {
                try {
                    outputs.put(key, JSON_MAPPER.readValue(task.getOutputJson(), Object.class));
                } catch (Exception e) {
                    outputs.put(key, task.getOutputJson());
                }
            }
        }
        return outputs;
    }

    private Object extractFieldPath(Map<String, Object> root, String path) {
        if (path == null || path.isBlank() || root == null) {
            return null;
        }
        Object current = root;
        for (String segment : path.trim().split("\\.")) {
            if (current instanceof Map<?, ?> map && map.containsKey(segment)) {
                current = map.get(segment);
            } else {
                return null;
            }
        }
        return current;
    }

    private WorkflowStatus readExecutionStatus(Long executionId) {
        return executionRepository.findById(executionId)
                .map(WorkflowExecution::getStatus)
                .orElse(null);
    }

    private boolean isTerminal(WorkflowStatus status) {
        return status == WorkflowStatus.COMPLETED
                || status == WorkflowStatus.FAILED
                || status == WorkflowStatus.CANCELLED;
    }

    private HttpHeaders buildResponseHeaders(HttpSyncTrigger trigger, Long executionId, String correlationId) {
        HttpHeaders hdrs = new HttpHeaders();
        hdrs.set("X-OrynX-Execution-Id", String.valueOf(executionId));
        hdrs.set("X-OrynX-Correlation-Id", correlationId);
        Map<String, String> custom = parseStringMap(trigger.getResponseHeadersJson());
        custom.forEach(hdrs::set);
        return hdrs;
    }

    private Map<String, Object> parseJsonBody(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return new LinkedHashMap<>();
        }
        try {
            return JSON_MAPPER.readValue(rawBody, MAP_TYPE);
        } catch (Exception ex) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "Request body must be a valid JSON object");
        }
    }

    private void validateRequiredFields(HttpSyncTrigger trigger, Map<String, Object> body) {
        List<String> required = parseStringList(trigger.getRequiredFieldsJson());
        for (String field : required) {
            Object val = body.get(field);
            if (val == null || (val instanceof String s && s.isBlank())) {
                throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "Missing required field: " + field);
            }
        }
    }

    private Map<String, String> redactSensitiveHeaders(Map<String, String> headers) {
        Map<String, String> clean = new LinkedHashMap<>();
        if (headers == null) return clean;
        headers.forEach((k, v) -> {
            String lk = k.toLowerCase(Locale.ROOT);
            if (!lk.equals("authorization") && !lk.equals(HEADER_API_KEY) && !lk.equals("cookie")) {
                clean.put(lk, v);
            }
        });
        return clean;
    }

    private Map<String, String> sanitizeResponseHeaders(Map<String, String> raw) {
        Map<String, String> clean = new LinkedHashMap<>();
        if (raw == null) return clean;
        raw.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) {
                String lk = k.trim().toLowerCase(Locale.ROOT);
                if (!BLOCKED_RESPONSE_HEADERS.contains(lk)) {
                    clean.put(k.trim(), v.trim());
                }
            }
        });
        return clean;
    }

    private HttpSyncTrigger requireOwned(Long triggerId) {
        Long userId = requireUserId();
        return triggerRepository.findByIdAndUserId(triggerId, userId)
                .orElseThrow(() -> new HttpTriggerException(HttpStatus.NOT_FOUND, "HTTP trigger not found: " + triggerId));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private String normalizeAndValidateKey(String raw) {
        String key = raw != null ? raw.trim().toLowerCase(Locale.ROOT) : "";
        if (!KEY_PATTERN.matcher(key).matches()) {
            throw new HttpTriggerException(
                    HttpStatus.BAD_REQUEST,
                    "triggerKey must be 3-64 lowercase alphanumeric characters, hyphens, or underscores"
            );
        }
        return key;
    }

    private String requireNonBlank(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, field + " must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, field + " must not exceed " + maxLen + " characters");
        }
        return trimmed;
    }

    private String trimOrNull(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private String nonBlank(String raw, String fallback) {
        return (raw != null && !raw.isBlank()) ? raw.trim() : fallback;
    }

    private void validateBounds(int status, int timeoutMs, int maxConcurrent) {
        if (status < 200 || status > 299) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "responseStatus must be between 200 and 299");
        }
        if (timeoutMs < 1000 || timeoutMs > 60000) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "responseTimeoutMs must be between 1000 and 60000");
        }
        if (maxConcurrent < 1 || maxConcurrent > 50) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "maxConcurrent must be between 1 and 50");
        }
    }

    private String generateApiKey() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return "orynx_ht_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private HttpSyncTriggerDtos.HttpTriggerResponse toResponse(HttpSyncTrigger entity, String oneTimeApiKey) {
        return new HttpSyncTriggerDtos.HttpTriggerResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getWorkflowId(),
                entity.getTriggerKey(),
                entity.getName(),
                entity.getHttpMethod().name(),
                entity.getAuthMode().name(),
                entity.getResponseStatus(),
                entity.getResponseTimeoutMs(),
                entity.getMaxConcurrent(),
                parseStringMap(entity.getResponseHeadersJson()),
                entity.getResponseFieldPath(),
                parseStringList(entity.getRequiredFieldsJson()),
                entity.isEnabled(),
                "/api/v1/http-triggers/invoke/" + entity.getTriggerKey(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                oneTimeApiKey
        );
    }

    private String writeJson(Object value) {
        try {
            return JSON_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new HttpTriggerException(HttpStatus.BAD_REQUEST, "Failed to serialize configuration");
        }
    }

    private Map<String, String> parseStringMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON_MAPPER.readValue(json, STRING_MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return JSON_MAPPER.readValue(json, LIST_TYPE);
        } catch (Exception e) {
            return List.of();
        }
    }
}
