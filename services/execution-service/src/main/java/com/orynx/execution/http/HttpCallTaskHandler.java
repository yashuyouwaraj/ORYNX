package com.orynx.execution.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.execution.dag.DagDataflowResolver;
import com.orynx.execution.dag.RetryBackoffCalculator;
import com.orynx.execution.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import com.orynx.execution.secrets.SecretResolver;
import com.orynx.execution.handler.TaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import io.opentelemetry.api.trace.Span;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Security-hardened outbound HTTP_CALL task handler.
 * Guarantees:
 * - Supports GET, POST, PUT, PATCH, DELETE over HTTP/1.1.
 * - Connects directly to the DNS-validated pinned IP (immune to DNS rebinding TOCTOU).
 * - Manually validates every redirect hop via SsrfProtectionValidator (up to maxRedirects=3)
 *   and strips Authorization headers on cross-origin redirects.
 * - Resolves {{secret:KEY}} placeholders strictly at runtime via SecretResolver and scrubs
 *   all resolved secret values from error messages, logs, checkpoints, and OTel spans.
 * - Enforces bounded concurrency (Semaphore), connect/read/total timeouts, 32 KB response cap,
 *   deterministic Idempotency-Key header, and retryable vs. non-retryable status classification.
 */
@Component
public class HttpCallTaskHandler implements TaskHandler {

    public static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    public static final Pattern SECRET_PLACEHOLDER = Pattern.compile("\\{\\{secret:([A-Za-z0-9._-]{1,64})\\}\\}");
    private static final Pattern HTTP_TOKEN_PATTERN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");
    private static final Pattern DIGITS_PATTERN = Pattern.compile("^[0-9]+$");
    private static final Pattern HEX_PATTERN = Pattern.compile("^[0-9A-Fa-f]+$");
    private static final int MAX_CONCURRENT_HTTP_CALLS = 32;
    private static final int MAX_CHUNK_TRAILERS = 64;
    private static final int MAX_CHUNK_TRAILER_BYTES = 8_192;
    private static final int MAX_PARSED_JSON_DEPTH = 8;
    private static final int MAX_OUTPUT_HEADERS = 32;
    private static final int MAX_OUTPUT_HEADERS_BYTES = 4_096;
    private static final Set<String> ALLOWED_RESPONSE_HEADERS = Set.of(
            "content-type",
            "content-length",
            "date",
            "etag",
            "last-modified",
            "cache-control",
            "retry-after",
            "location",
            "x-request-id",
            "x-correlation-id",
            "x-ratelimit-limit",
            "x-ratelimit-remaining",
            "x-ratelimit-reset"
    );
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    interface SocketConnector {
        Socket createPlainSocket();

        SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) throws IOException;
    }

    private static final SocketConnector DEFAULT_SOCKET_CONNECTOR = new SocketConnector() {
        @Override
        public Socket createPlainSocket() {
            return new Socket();
        }

        @Override
        public SSLSocket upgradeToTls(Socket rawSocket, String originalHost, int port) throws IOException {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            return (SSLSocket) factory.createSocket(rawSocket, originalHost, port, true);
        }
    };

    private final SsrfProtectionValidator ssrfValidator;
    private final HttpExecutionProperties properties;
    private final SecretResolver secretResolver;
    private final SocketConnector socketConnector;
    private final HttpHostResilienceRegistry resilienceRegistry;
    private final Semaphore connectionLimiter = new Semaphore(MAX_CONCURRENT_HTTP_CALLS);

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    @Autowired(required = false)
    private HttpGovernanceClient governanceClient;

    private boolean governanceProdProfile = false;

    @Autowired(required = false)
    void applyGovernanceEnvironment(Environment env) {
        if (env == null) {
            return;
        }
        this.governanceProdProfile = Arrays.stream(env.getActiveProfiles())
                .filter(Objects::nonNull)
                .map(p -> p.trim().toLowerCase(Locale.ROOT))
                .anyMatch(p -> p.equals("prod") || p.equals("production") || p.equals("staging"));
    }

    void setExecutionMetrics(ExecutionMetrics executionMetrics) {
        this.executionMetrics = executionMetrics;
    }

    void setGovernanceClient(HttpGovernanceClient governanceClient) {
        this.governanceClient = governanceClient;
    }

    void setGovernanceProdProfile(boolean governanceProdProfile) {
        this.governanceProdProfile = governanceProdProfile;
    }

    @Autowired
    public HttpCallTaskHandler(
            SsrfProtectionValidator ssrfValidator,
            HttpExecutionProperties properties,
            @Autowired(required = false) SecretResolver secretResolver
    ) {
        this(ssrfValidator, properties, secretResolver, DEFAULT_SOCKET_CONNECTOR, null);
    }

    HttpCallTaskHandler(
            SsrfProtectionValidator ssrfValidator,
            HttpExecutionProperties properties,
            SecretResolver secretResolver,
            SocketConnector socketConnector
    ) {
        this(ssrfValidator, properties, secretResolver, socketConnector, null);
    }

    HttpCallTaskHandler(
            SsrfProtectionValidator ssrfValidator,
            HttpExecutionProperties properties,
            SecretResolver secretResolver,
            SocketConnector socketConnector,
            HttpHostResilienceRegistry resilienceRegistry
    ) {
        this.ssrfValidator = ssrfValidator;
        this.properties = properties != null ? properties : new HttpExecutionProperties();
        this.secretResolver = secretResolver;
        this.socketConnector = socketConnector != null ? socketConnector : DEFAULT_SOCKET_CONNECTOR;
        this.resilienceRegistry = resilienceRegistry != null
                ? resilienceRegistry
                : new HttpHostResilienceRegistry(this.properties);
    }

    @Override
    public String getTaskType() {
        return "HTTP_CALL";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) throws Exception {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        String rawUrl = cfg.get("url") != null ? String.valueOf(cfg.get("url")).trim() : "";
        String method = cfg.get("method") != null
                ? String.valueOf(cfg.get("method")).trim().toUpperCase(Locale.ROOT)
                : "GET";

        if (rawUrl.isBlank()) {
            return TaskHandlerResult.nonRetryableFailed("HTTP_CALL requires a non-blank 'url'");
        }
        if (!ALLOWED_METHODS.contains(method)) {
            return TaskHandlerResult.nonRetryableFailed("Unsupported HTTP_CALL method: " + method);
        }

        List<String> resolvedSecrets = new ArrayList<>();
        Set<String> secretBearingHeaders = new HashSet<>();
        AtomicBoolean bodyContainsSecret = new AtomicBoolean(false);
        Set<String> allowedAncestors = (context.getAncestorKeys() != null && !context.getAncestorKeys().isEmpty())
                ? context.getAncestorKeys()
                : (context.getUpstreamOutputs() != null ? context.getUpstreamOutputs().keySet() : Set.of());
        Map<String, Map<String, Object>> upstreamOutputs = context.getUpstreamOutputs() != null
                ? context.getUpstreamOutputs()
                : Map.of();

        Map<String, Object> executionInput = context.getExecutionInput() != null
                ? context.getExecutionInput()
                : Map.of();

        Map<String, Object> executionMemory = context.getExecutionMemory() != null
                ? context.getExecutionMemory()
                : Map.of();

        Map<String, Object> agentProfile = context.getAgentProfile() != null
                ? context.getAgentProfile()
                : Map.of();

        Map<String, Object> agentMemory = context.getAgentMemory() != null
                ? context.getAgentMemory()
                : Map.of();

        long startNanos = System.nanoTime();
        AtomicBoolean requestDispatched = new AtomicBoolean(false);
        boolean idempotentSafe = Boolean.TRUE.equals(cfg.get("idempotentSafe"));
        String currentHost = null;
        String effectiveMethod = method;
        try {
            // Single-pass resolution for URL (dataflow only; secrets forbidden in URLs; control chars rejected)
            String resolvedUrl = resolveUrl(rawUrl, allowedAncestors, upstreamOutputs, executionInput, executionMemory, agentProfile, agentMemory);

            // WS-3R: Authorize with orchestrator BEFORE decrypting any secrets or opening any socket.
            boolean requireGovernance = properties.isGovernanceEnabled()
                    || governanceProdProfile
                    || hasNonBlankText(cfg.get("orgKey"))
                    || cfg.get("approvalWaitId") != null;
            if (requireGovernance) {
                TaskHandlerResult gateResult = enforceGovernance(
                        cfg, context, method, resolvedUrl,
                        allowedAncestors, upstreamOutputs, executionInput, executionMemory,
                        agentProfile, agentMemory, startNanos
                );
                if (gateResult != null) {
                    return gateResult;
                }
            }

            Map<String, String> headers = resolveHeaders(
                    cfg.get("headers"), context.getUserId(), allowedAncestors, upstreamOutputs, executionInput, executionMemory,
                    agentProfile, agentMemory, resolvedSecrets, secretBearingHeaders);
            String body = resolveBody(
                    cfg.get("body"), context.getUserId(), allowedAncestors, upstreamOutputs, executionInput, executionMemory,
                    agentProfile, agentMemory, resolvedSecrets, bodyContainsSecret);

            // Deterministic Idempotency-Key for at-least-once safety unless caller provided one
            boolean hasIdempotencyKey = headers.keySet().stream()
                    .anyMatch(k -> k.equalsIgnoreCase("Idempotency-Key"));
            if (!hasIdempotencyKey) {
                headers.put("Idempotency-Key", buildIdempotencyKey(context));
            }

            if (!connectionLimiter.tryAcquire()) {
                recordBulkheadRejection("GLOBAL_POOL", method, startNanos);
                return failureResult(HttpOutcome.NOT_DISPATCHED, "BULKHEAD", method, null, true,
                        "HTTP_CALL outbound concurrency pool saturated");
            }

            try {
                return executeWithRedirects(
                        method, resolvedUrl, headers, secretBearingHeaders, body, bodyContainsSecret.get(),
                        idempotentSafe, context, resolvedSecrets, requestDispatched, startNanos);
            } finally {
                connectionLimiter.release();
            }
        } catch (DagDataflowResolver.DataflowResolutionException dre) {
            recordOutcomeAndError(effectiveMethod, HttpOutcome.NOT_DISPATCHED, "VALIDATION", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "VALIDATION", effectiveMethod, null, false,
                    "HTTP_CALL dataflow error: " + redactSecrets(dre.getMessage(), resolvedSecrets));
        } catch (SsrfViolationException ssrf) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpSsrfBlocked();
            }
            recordOutcomeAndError(effectiveMethod, HttpOutcome.NOT_DISPATCHED, "SSRF", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "SSRF", effectiveMethod, null, false,
                    "SSRF policy violation: " + redactSecrets(ssrf.getMessage(), resolvedSecrets));
        } catch (SecretResolutionException sre) {
            recordOutcomeAndError(effectiveMethod, HttpOutcome.NOT_DISPATCHED, "SECRET", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "SECRET", effectiveMethod, null, false,
                    redactSecrets(sre.getMessage(), resolvedSecrets));
        } catch (HttpHostResilienceRegistry.CircuitOpenException coe) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpCircuitBreakerRejected(coe.getReason());
            }
            recordOutcomeAndError(effectiveMethod, HttpOutcome.NOT_DISPATCHED, "CIRCUIT_OPEN", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "CIRCUIT_OPEN", effectiveMethod, null, false,
                    "Destination circuit breaker rejected request");
        } catch (HttpHostResilienceRegistry.BulkheadRejectedException bre) {
            recordBulkheadRejection(bre.getReason(), effectiveMethod, startNanos);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "BULKHEAD", effectiveMethod, null, true,
                    "Per-host HTTP_CALL bulkhead rejected request");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            recordBulkheadRejection("INTERRUPTED", effectiveMethod, startNanos);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "BULKHEAD", effectiveMethod, null, false,
                    "HTTP_CALL interrupted before dispatch");
        } catch (ResponseTooLargeException rtle) {
            recordOutcomeAndError(effectiveMethod, HttpOutcome.PROVIDER_REJECTED, "SIZE_CAP", startNanos, false);
            return failureResult(HttpOutcome.PROVIDER_REJECTED, "SIZE_CAP", effectiveMethod, null, false,
                    redactSecrets(rtle.getMessage(), resolvedSecrets));
        } catch (SocketTimeoutException ste) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(effectiveMethod, "ERROR");
            }
            boolean dispatched = requestDispatched.get();
            HttpOutcome outcome = dispatched ? HttpOutcome.OUTCOME_UNKNOWN : HttpOutcome.NOT_DISPATCHED;
            boolean retryEligible = dispatched
                    ? isUnknownOutcomeRetryEligible(effectiveMethod, idempotentSafe)
                    : true;
            recordOutcomeAndError(effectiveMethod, outcome, "TIMEOUT", startNanos, retryEligible);
            return failureResult(outcome, "TIMEOUT", effectiveMethod, null, retryEligible,
                    dispatched ? "HTTP_CALL timed out after request transmission" : "HTTP_CALL timed out before dispatch");
        } catch (IOException ioe) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(effectiveMethod, "ERROR");
            }
            boolean dispatched = requestDispatched.get();
            HttpOutcome outcome = dispatched ? HttpOutcome.OUTCOME_UNKNOWN : HttpOutcome.NOT_DISPATCHED;
            String category = dispatched ? "NETWORK" : "CONNECT";
            boolean retryEligible = dispatched
                    ? isUnknownOutcomeRetryEligible(effectiveMethod, idempotentSafe)
                    : true;
            recordOutcomeAndError(effectiveMethod, outcome, category, startNanos, retryEligible);
            String msg = dispatched
                    ? "HTTP_CALL network error after request transmission: "
                    : "HTTP_CALL network error before dispatch: ";
            return failureResult(outcome, category, effectiveMethod, null, retryEligible,
                    msg + redactSecrets(ioe.getMessage(), resolvedSecrets));
        } catch (IllegalArgumentException iae) {
            HttpOutcome outcome = requestDispatched.get() ? HttpOutcome.OUTCOME_UNKNOWN : HttpOutcome.NOT_DISPATCHED;
            boolean retryEligible = false;
            recordOutcomeAndError(effectiveMethod, outcome, "VALIDATION", startNanos, retryEligible);
            return failureResult(outcome, "VALIDATION", effectiveMethod, null, retryEligible,
                    redactSecrets(iae.getMessage(), resolvedSecrets));
        } catch (Exception ex) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(effectiveMethod, "ERROR");
            }
            HttpOutcome outcome = requestDispatched.get() ? HttpOutcome.OUTCOME_UNKNOWN : HttpOutcome.NOT_DISPATCHED;
            recordOutcomeAndError(effectiveMethod, outcome, "INTERNAL", startNanos, false);
            return failureResult(outcome, "INTERNAL", effectiveMethod, null, false,
                    redactSecrets(ex.getMessage(), resolvedSecrets));
        }
    }

    private TaskHandlerResult executeWithRedirects(
            String method,
            String initialUrl,
            Map<String, String> originalHeaders,
            Set<String> secretBearingHeaders,
            String body,
            boolean bodyContainsSecret,
            boolean idempotentSafe,
            TaskHandlerContext context,
            List<String> resolvedSecrets,
            AtomicBoolean requestDispatched,
            long startNanos
    ) throws IOException, InterruptedException {
        int maxRedirects = Math.max(0, properties.getMaxRedirects());
        SsrfProtectionValidator.ValidatedTarget target = ssrfValidator.validateUrl(initialUrl);
        Map<String, String> currentHeaders = new LinkedHashMap<>(originalHeaders);
        String currentMethod = method;
        String currentBody = body;

        long deadlineMs = System.currentTimeMillis() + Math.max(500L, context.getTimeoutMs() > 0 ? context.getTimeoutMs() : 30_000L);

        for (int hop = 0; hop <= maxRedirects; hop++) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 0) {
                requestDispatched.set(false);
                throw new SocketTimeoutException("Total HTTP_CALL execution deadline exceeded");
            }

            // Reset dispatch marker for this hop (previous hop returned a definitive 3xx)
            requestDispatched.set(false);
            String host = target.originalHost();
            HttpHostResilienceRegistry.PermitLease lease = resilienceRegistry.acquire(host);
            HttpResponseData response;
            try {
                response = sendPinnedRequest(target, currentMethod, currentHeaders, currentBody, remainingMs, requestDispatched);
            } catch (ResponseTooLargeException rtle) {
                // Definitive oversized response received; do not trip availability breaker
                throw rtle;
            } catch (IOException ioe) {
                resilienceRegistry.recordAvailabilityFailure(host);
                throw ioe;
            } finally {
                resilienceRegistry.release(lease);
            }

            int status = response.statusCode();
            recordSpanAndMetrics(currentMethod, host, status);

            if (isRedirect(status)) {
                resilienceRegistry.recordSuccess(host);
                if (hop == maxRedirects) {
                    recordOutcomeAndError(currentMethod, HttpOutcome.PROVIDER_REJECTED, "REDIRECT", startNanos, false);
                    return failureResult(HttpOutcome.PROVIDER_REJECTED, "REDIRECT", currentMethod, status, false,
                            "HTTP_CALL exceeded maximum redirect limit of " + maxRedirects);
                }
                String location = response.headers().get("location");
                SsrfProtectionValidator.ValidatedTarget nextTarget = ssrfValidator.validateRedirect(target.uri(), location);

                // On cross-origin redirects: refuse secret-bearing request bodies fail-closed,
                // and strip standard auth headers plus all secret-bearing custom headers.
                if (!sameOrigin(target, nextTarget)) {
                    if (bodyContainsSecret && currentBody != null && !currentBody.isEmpty()) {
                        recordOutcomeAndError(currentMethod, HttpOutcome.NOT_DISPATCHED, "REDIRECT", startNanos, false);
                        return failureResult(HttpOutcome.NOT_DISPATCHED, "REDIRECT", currentMethod, status, false,
                                "HTTP_CALL cross-origin redirect refused for request containing resolved secrets in body");
                    }
                    currentHeaders.entrySet().removeIf(e -> {
                        String lower = e.getKey().toLowerCase(Locale.ROOT);
                        return lower.equals("authorization")
                                || lower.equals("cookie")
                                || lower.equals("x-api-key")
                                || secretBearingHeaders.contains(lower);
                    });
                }
                if (status == 303 || ((status == 301 || status == 302) && "POST".equals(currentMethod))) {
                    currentMethod = "GET";
                    currentBody = null;
                    currentHeaders.entrySet().removeIf(e -> {
                        String lower = e.getKey().toLowerCase(Locale.ROOT);
                        return lower.equals("content-type")
                                || lower.equals("content-length")
                                || lower.equals("content-encoding")
                                || lower.equals("content-language")
                                || lower.equals("content-location");
                    });
                }
                target = nextTarget;
                continue;
            }

            if (status >= 200 && status < 300) {
                resilienceRegistry.recordSuccess(host);
            } else if (status == 500 || status == 502 || status == 503 || status == 504) {
                resilienceRegistry.recordAvailabilityFailure(host);
            } else if (status >= 400 && status < 500) {
                // Permanent 4xx / 429 are NOT host availability outages for circuit-breaker tripping
                resilienceRegistry.recordSuccess(host);
            }

            return classifyResponse(currentMethod, status, response.body(), response.headers(), resolvedSecrets, idempotentSafe, startNanos);
        }

        recordOutcomeAndError(currentMethod, HttpOutcome.PROVIDER_REJECTED, "REDIRECT", startNanos, false);
        return failureResult(HttpOutcome.PROVIDER_REJECTED, "REDIRECT", currentMethod, null, false,
                "HTTP_CALL exceeded maximum redirect limit");
    }

    private HttpResponseData sendPinnedRequest(
            SsrfProtectionValidator.ValidatedTarget target,
            String method,
            Map<String, String> headers,
            String body,
            long remainingMs,
            AtomicBoolean requestDispatched
    ) throws IOException {
        int connectTimeout = (int) Math.min(properties.getConnectTimeoutMs(), remainingMs);
        int readTimeout = (int) Math.min(properties.getReadTimeoutMs(), remainingMs);
        int maxBytes = Math.max(1024, properties.getMaxResponseBytes());

        Socket rawSocket = socketConnector.createPlainSocket();
        Socket activeSocket = null;
        try {
            rawSocket.connect(new InetSocketAddress(target.pinnedAddress(), target.port()), Math.max(100, connectTimeout));
            rawSocket.setSoTimeout(Math.max(100, readTimeout));

            if (target.https()) {
                SSLSocket sslSocket = socketConnector.upgradeToTls(rawSocket, target.originalHost(), target.port());
                activeSocket = sslSocket;
                SSLParameters sslParams = sslSocket.getSSLParameters();
                sslParams.setEndpointIdentificationAlgorithm("HTTPS");
                sslParams.setServerNames(List.of(new SNIHostName(target.originalHost())));
                sslSocket.setSSLParameters(sslParams);
                sslSocket.startHandshake();
            } else {
                activeSocket = rawSocket;
            }
        } catch (Throwable t) {
            closeQuietly(activeSocket, t);
            if (activeSocket != rawSocket) {
                closeQuietly(rawSocket, t);
            }
            throw t;
        }

        try (Socket socket = activeSocket) {
            String pathAndQuery = buildRequestTarget(target.uri());
            String hostHeader = formatHostHeader(target);
            byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];

            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(pathAndQuery).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHeader).append("\r\n");
            req.append("Connection: close\r\n");
            req.append("User-Agent: OrynX-HttpCall/1.0\r\n");

            boolean hasContentType = false;
            for (Map.Entry<String, String> h : headers.entrySet()) {
                String k = sanitizeHeaderToken(h.getKey());
                String v = sanitizeHeaderValue(h.getValue());
                if (k.equalsIgnoreCase("Host") || k.equalsIgnoreCase("Connection") || k.equalsIgnoreCase("Content-Length")) {
                    continue;
                }
                if (k.equalsIgnoreCase("Content-Type")) {
                    hasContentType = true;
                }
                req.append(k).append(": ").append(v).append("\r\n");
            }
            if (bodyBytes.length > 0) {
                if (!hasContentType) {
                    req.append("Content-Type: application/json\r\n");
                }
                req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            }
            req.append("\r\n");

            // Conservative dispatch boundary (WS-4B): flip BEFORE writing any request byte.
            // Any failure during/after write (partial write, reset, read timeout, truncation) -> OUTCOME_UNKNOWN.
            OutputStream out = socket.getOutputStream();
            requestDispatched.set(true);
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (bodyBytes.length > 0) {
                out.write(bodyBytes);
            }
            out.flush();

            return readBoundedHttpResponse(socket.getInputStream(), maxBytes);
        }
    }

    private HttpResponseData readBoundedHttpResponse(InputStream in, int maxResponseBytes) throws IOException {
        BufferedInputStream bin = new BufferedInputStream(in, 4096);
        String statusLine = readLine(bin);
        if (statusLine == null || !statusLine.startsWith("HTTP/")) {
            throw new IOException("Invalid HTTP response status line");
        }
        String[] parts = statusLine.split(" ");
        if (parts.length < 2) {
            throw new IOException("Malformed HTTP status line");
        }
        int statusCode;
        try {
            statusCode = Integer.parseInt(parts[1]);
        } catch (NumberFormatException nfe) {
            throw new IOException("Non-numeric HTTP status code");
        }

        Map<String, String> respHeaders = new LinkedHashMap<>();
        String line;
        int headerCount = 0;
        int contentLengthHeaderCount = 0;
        boolean hasTransferEncoding = false;
        while ((line = readLine(bin)) != null && !line.isEmpty()) {
            if (++headerCount > 128) {
                throw new IOException("Response exceeded maximum header count");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                if ("content-length".equals(name)) {
                    contentLengthHeaderCount++;
                    if (contentLengthHeaderCount > 1) {
                        throw new IOException("Duplicate Content-Length headers are not permitted");
                    }
                    respHeaders.put(name, val);
                } else if ("transfer-encoding".equals(name)) {
                    hasTransferEncoding = true;
                    respHeaders.merge(name, val, (prev, next) -> prev + ", " + next);
                } else {
                    respHeaders.put(name, val);
                }
            }
        }

        if (hasTransferEncoding && contentLengthHeaderCount > 0) {
            throw new IOException("Ambiguous HTTP framing: both Transfer-Encoding and Content-Length headers present");
        }

        byte[] bodyBytes;
        if (hasTransferEncoding) {
            String transferEncoding = respHeaders.getOrDefault("transfer-encoding", "").trim().toLowerCase(Locale.ROOT);
            if (!"chunked".equals(transferEncoding)) {
                throw new IOException("Unsupported or ambiguous Transfer-Encoding header");
            }
            bodyBytes = readChunkedBody(bin, maxResponseBytes);
        } else {
            bodyBytes = readFixedOrEofBody(bin, respHeaders.get("content-length"), maxResponseBytes);
        }

        return new HttpResponseData(statusCode, respHeaders, new String(bodyBytes, StandardCharsets.UTF_8));
    }

    private byte[] readFixedOrEofBody(InputStream in, String contentLengthHeader, int maxBytes) throws IOException {
        long declared = -1L;
        if (contentLengthHeader != null) {
            String trimmed = contentLengthHeader.trim();
            if (trimmed.isEmpty() || !DIGITS_PATTERN.matcher(trimmed).matches()) {
                throw new IOException("Invalid Content-Length header");
            }
            try {
                declared = Long.parseLong(trimmed);
            } catch (NumberFormatException nfe) {
                throw new IOException("Content-Length header overflow");
            }
            if (declared > maxBytes) {
                throw new ResponseTooLargeException("HTTP response body exceeds maximum limit of " + maxBytes + " bytes");
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        if (declared >= 0) {
            while (total < declared) {
                int toRead = (int) Math.min(buf.length, declared - total);
                int n = in.read(buf, 0, toRead);
                if (n == -1) {
                    throw new IOException("Truncated HTTP response body: expected " + declared + " bytes, got " + total);
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
        }
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new ResponseTooLargeException("HTTP response body exceeds maximum limit of " + maxBytes + " bytes");
            }
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private byte[] readChunkedBody(BufferedInputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long total = 0L;
        while (true) {
            String sizeLine = readLineStrictCrlf(in);
            if (sizeLine == null) {
                throw new IOException("Truncated HTTP chunked response");
            }
            if (sizeLine.isEmpty()) {
                throw new IOException("Empty HTTP chunk-size line");
            }
            int semi = sizeLine.indexOf(';');
            String rawHex = semi >= 0 ? sizeLine.substring(0, semi) : sizeLine;
            String hex = stripTrailingOws(rawHex);
            if (hex.isEmpty()) {
                throw new IOException("Empty HTTP chunk-size line");
            }
            if (hex.startsWith("-") || hex.startsWith("+")) {
                throw new IOException("Invalid signed HTTP chunk size");
            }
            if (!HEX_PATTERN.matcher(hex).matches()) {
                throw new IOException("Malformed HTTP chunk size");
            }
            if (semi >= 0) {
                validateChunkExtensions(sizeLine.substring(semi + 1));
            }
            long chunkSize;
            try {
                chunkSize = Long.parseLong(hex, 16);
            } catch (NumberFormatException nfe) {
                throw new IOException("HTTP chunk size overflow");
            }
            if (chunkSize == 0) {
                readAndValidateChunkTrailers(in);
                break;
            }
            if (chunkSize > maxBytes || total + chunkSize > maxBytes) {
                throw new ResponseTooLargeException("HTTP chunked response body exceeds maximum limit of " + maxBytes + " bytes");
            }
            byte[] chunk = in.readNBytes((int) chunkSize);
            if (chunk.length < chunkSize) {
                throw new IOException("Truncated HTTP chunked response");
            }
            int cr = in.read();
            int lf = in.read();
            if (cr != '\r' || lf != '\n') {
                throw new IOException("Missing or invalid CRLF after HTTP chunk payload");
            }
            baos.write(chunk);
            total += chunk.length;
        }
        return baos.toByteArray();
    }

    private void readAndValidateChunkTrailers(BufferedInputStream in) throws IOException {
        int trailerCount = 0;
        int trailerBytes = 0;
        while (true) {
            String trailerLine = readLineStrictCrlf(in);
            if (trailerLine == null) {
                throw new IOException("Truncated HTTP chunked terminator");
            }
            if (trailerLine.isEmpty()) {
                return;
            }
            if (++trailerCount > MAX_CHUNK_TRAILERS) {
                throw new IOException("HTTP chunked response exceeded maximum trailer count");
            }
            trailerBytes += trailerLine.length() + 2;
            if (trailerBytes > MAX_CHUNK_TRAILER_BYTES) {
                throw new IOException("HTTP chunked response exceeded maximum trailer size");
            }
            int colon = trailerLine.indexOf(':');
            if (colon <= 0) {
                throw new IOException("Malformed HTTP chunk trailer");
            }
            String name = trailerLine.substring(0, colon);
            if (!HTTP_TOKEN_PATTERN.matcher(name).matches()) {
                throw new IOException("Malformed HTTP chunk trailer name");
            }
            String val = trailerLine.substring(colon + 1);
            for (int i = 0; i < val.length(); i++) {
                char c = val.charAt(i);
                if ((c < 0x20 && c != '\t') || c == 0x7F) {
                    throw new IOException("Malformed HTTP chunk trailer value");
                }
            }
        }
    }

    private void validateChunkExtensions(String extSection) throws IOException {
        if (extSection == null || extSection.isEmpty()) {
            throw new IOException("Malformed HTTP chunk extension");
        }
        int i = 0;
        int len = extSection.length();
        while (true) {
            while (i < len && (extSection.charAt(i) == ' ' || extSection.charAt(i) == '\t')) {
                i++;
            }
            int nameStart = i;
            while (i < len && extSection.charAt(i) != '=' && extSection.charAt(i) != ';'
                    && extSection.charAt(i) != ' ' && extSection.charAt(i) != '\t') {
                i++;
            }
            String name = extSection.substring(nameStart, i);
            if (name.isEmpty() || !HTTP_TOKEN_PATTERN.matcher(name).matches()) {
                throw new IOException("Malformed HTTP chunk extension name");
            }
            while (i < len && (extSection.charAt(i) == ' ' || extSection.charAt(i) == '\t')) {
                i++;
            }
            if (i < len && extSection.charAt(i) == '=') {
                i++;
                while (i < len && (extSection.charAt(i) == ' ' || extSection.charAt(i) == '\t')) {
                    i++;
                }
                if (i >= len) {
                    throw new IOException("Malformed HTTP chunk extension value");
                }
                if (extSection.charAt(i) == '"') {
                    i++;
                    boolean closed = false;
                    while (i < len) {
                        char c = extSection.charAt(i++);
                        if (c == '\\') {
                            if (i >= len) {
                                throw new IOException("Malformed HTTP chunk extension quoted value");
                            }
                            char escaped = extSection.charAt(i++);
                            if ((escaped < 0x20 && escaped != '\t') || escaped == 0x7F) {
                                throw new IOException("Malformed HTTP chunk extension quoted value");
                            }
                        } else if (c == '"') {
                            closed = true;
                            break;
                        } else if ((c < 0x20 && c != '\t') || c == 0x7F) {
                            throw new IOException("Malformed HTTP chunk extension quoted value");
                        }
                    }
                    if (!closed) {
                        throw new IOException("Unterminated HTTP chunk extension quoted value");
                    }
                } else {
                    int valStart = i;
                    while (i < len && extSection.charAt(i) != ';' && extSection.charAt(i) != ' ' && extSection.charAt(i) != '\t') {
                        i++;
                    }
                    String val = extSection.substring(valStart, i);
                    if (val.isEmpty() || !HTTP_TOKEN_PATTERN.matcher(val).matches()) {
                        throw new IOException("Malformed HTTP chunk extension value");
                    }
                }
                while (i < len && (extSection.charAt(i) == ' ' || extSection.charAt(i) == '\t')) {
                    i++;
                }
            }
            if (i == len) {
                return;
            }
            if (extSection.charAt(i) == ';') {
                i++;
                if (i == len) {
                    throw new IOException("Malformed trailing semicolon in HTTP chunk extension");
                }
                continue;
            }
            throw new IOException("Malformed HTTP chunk extension syntax");
        }
    }

    private String stripTrailingOws(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
            end--;
        }
        return s.substring(0, end);
    }

    private String readLineStrictCrlf(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            if (++count > 8192) {
                throw new IOException("HTTP chunk line exceeded maximum length");
            }
            if (b == '\n') {
                if (prev != '\r') {
                    throw new IOException("Invalid HTTP chunk framing: missing CR before LF");
                }
                byte[] bytes = line.toByteArray();
                return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
            }
            line.write(b);
            prev = b;
        }
        if (line.size() == 0) {
            return null;
        }
        throw new IOException("Truncated HTTP chunk framing: missing CRLF");
    }

    private String readLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int prev = -1;
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            if (++count > 8192) {
                throw new IOException("HTTP header line exceeded maximum length");
            }
            if (b == '\n') {
                byte[] bytes = line.toByteArray();
                int len = (prev == '\r' && bytes.length > 0) ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            line.write(b);
            prev = b;
        }
        if (line.size() == 0) {
            return null;
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    private TaskHandlerResult classifyResponse(
            String method,
            int statusCode,
            String body,
            Map<String, String> responseHeaders,
            List<String> resolvedSecrets,
            boolean idempotentSafe,
            long startNanos
    ) {
        if (statusCode >= 200 && statusCode < 300) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpOutcome(method, HttpOutcome.PROVIDER_ACCEPTED.name());
                executionMetrics.recordHttpDuration(method, HttpOutcome.PROVIDER_ACCEPTED.name(), elapsedMs(startNanos));
            }
            String safeBody = redactSecrets(body, resolvedSecrets);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("statusCode", statusCode);
            out.put("outcome", HttpOutcome.PROVIDER_ACCEPTED.name());
            out.put("body", safeBody);

            // Parse structured JSON ONLY from the already-redacted body (bounded depth, non-fatal on non-JSON)
            Object parsedJson = parseBoundedJson(safeBody);
            if (parsedJson != null) {
                out.put("json", parsedJson);
            }

            // Safe, redacted response headers (excludes auth/cookie headers, bounded count & bytes)
            Map<String, String> safeHeaders = extractSafeResponseHeaders(responseHeaders, resolvedSecrets);
            if (!safeHeaders.isEmpty()) {
                out.put("headers", safeHeaders);
            }
            return TaskHandlerResult.ok(out);
        }
        if (statusCode == 408 || statusCode == 429 || statusCode == 503) {
            Long retryAfterMs = null;
            if ((statusCode == 429 || statusCode == 503) && responseHeaders != null) {
                retryAfterMs = parseBoundedRetryAfterMs(
                        responseHeaders.get("retry-after"),
                        Clock.systemUTC(),
                        RetryBackoffCalculator.MAX_ALLOWED_BACKOFF_MS
                );
            }
            String cat = statusCode >= 500 ? "HTTP_5XX" : "HTTP_4XX";
            recordOutcomeAndError(method, HttpOutcome.RETRYABLE_PROVIDER_RESPONSE, cat, startNanos, true);
            return failureResult(HttpOutcome.RETRYABLE_PROVIDER_RESPONSE, cat, method, statusCode, true,
                    retryAfterMs, "HTTP_CALL failed with retryable status " + statusCode);
        }
        if (statusCode == 502 || statusCode == 504) {
            boolean retryEligible = isUnknownOutcomeRetryEligible(method, idempotentSafe);
            recordOutcomeAndError(method, HttpOutcome.OUTCOME_UNKNOWN, "HTTP_5XX", startNanos, retryEligible);
            return failureResult(HttpOutcome.OUTCOME_UNKNOWN, "HTTP_5XX", method, statusCode, retryEligible,
                    "HTTP_CALL outcome unknown after status " + statusCode);
        }
        if (statusCode == 500) {
            boolean isNonIdempotent = "POST".equals(method) || "PATCH".equals(method);
            HttpOutcome outcome = isNonIdempotent && !idempotentSafe
                    ? HttpOutcome.OUTCOME_UNKNOWN
                    : HttpOutcome.RETRYABLE_PROVIDER_RESPONSE;
            boolean retryEligible = outcome == HttpOutcome.RETRYABLE_PROVIDER_RESPONSE
                    || isUnknownOutcomeRetryEligible(method, idempotentSafe);
            recordOutcomeAndError(method, outcome, "HTTP_5XX", startNanos, retryEligible);
            return failureResult(outcome, "HTTP_5XX", method, statusCode, retryEligible,
                    "HTTP_CALL failed with status " + statusCode);
        }
        String cat = statusCode >= 500 ? "HTTP_5XX" : "HTTP_4XX";
        recordOutcomeAndError(method, HttpOutcome.PROVIDER_REJECTED, cat, startNanos, false);
        return failureResult(HttpOutcome.PROVIDER_REJECTED, cat, method, statusCode, false,
                "HTTP_CALL failed with non-retryable status " + statusCode);
    }

    private boolean isUnknownOutcomeRetryEligible(String method, boolean idempotentSafe) {
        if ("POST".equals(method) || "PATCH".equals(method)) {
            return false;
        }
        if ("PUT".equals(method) || "DELETE".equals(method)) {
            return idempotentSafe;
        }
        // GET, HEAD, OPTIONS: only retry unknown post-dispatch when explicitly configured safe
        return idempotentSafe || properties.isRetryUnknownOnSafeMethods();
    }

    private TaskHandlerResult failureResult(
            HttpOutcome outcome,
            String errorCategory,
            String method,
            Integer statusCode,
            boolean retryEligible,
            String message
    ) {
        return failureResult(outcome, errorCategory, method, statusCode, retryEligible, null, message);
    }

    private TaskHandlerResult failureResult(
            HttpOutcome outcome,
            String errorCategory,
            String method,
            Integer statusCode,
            boolean retryEligible,
            Long retryAfterMs,
            String message
    ) {
        String diag = "HTTP_CALL [outcome=" + outcome.name()
                + " category=" + errorCategory
                + " method=" + method
                + " status=" + (statusCode != null ? statusCode : "none")
                + " retryEligible=" + retryEligible
                + "]: " + message;
        return retryEligible
                ? TaskHandlerResult.failed(diag, retryAfterMs)
                : TaskHandlerResult.nonRetryableFailed(diag);
    }

    private void recordOutcomeAndError(
            String method,
            HttpOutcome outcome,
            String errorCategory,
            long startNanos,
            boolean retryEligible
    ) {
        if (executionMetrics == null) {
            return;
        }
        executionMetrics.recordHttpOutcome(method, outcome.name());
        executionMetrics.recordHttpError(method, errorCategory);
        executionMetrics.recordHttpDuration(method, outcome.name(), elapsedMs(startNanos));
        if (retryEligible) {
            executionMetrics.recordHttpRetry(method, outcome.name());
        }
    }

    private void recordBulkheadRejection(String reason, String method, long startNanos) {
        if (executionMetrics != null) {
            executionMetrics.recordHttpBulkheadRejected(reason);
        }
        recordOutcomeAndError(method, HttpOutcome.NOT_DISPATCHED, "BULKHEAD", startNanos,
                !"INTERRUPTED".equalsIgnoreCase(reason));
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /**
     * Parses HTTP Retry-After header (RFC 9110 §10.2.3: delta-seconds or HTTP-date)
     * and clamps the result to [0, maxBackoffMs]. Malformed or negative values return null.
     */
    public static Long parseBoundedRetryAfterMs(String rawHeader, Clock clock, long maxBackoffMs) {
        if (rawHeader == null || rawHeader.isBlank() || maxBackoffMs <= 0L) {
            return null;
        }
        String trimmed = rawHeader.trim();
        // 1. Delta-seconds (strict non-negative ASCII digits)
        if (DIGITS_PATTERN.matcher(trimmed).matches()) {
            try {
                long seconds = Long.parseLong(trimmed);
                if (seconds > maxBackoffMs / 1000L) {
                    return maxBackoffMs;
                }
                return Math.min(seconds * 1000L, maxBackoffMs);
            } catch (NumberFormatException overflow) {
                return maxBackoffMs;
            }
        }
        // Reject explicit negative numbers immediately
        if (trimmed.startsWith("-")) {
            return null;
        }
        // 2. HTTP-date (RFC 1123 IMF-fixdate)
        try {
            ZonedDateTime target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME);
            long nowMs = (clock != null ? clock : Clock.systemUTC()).millis();
            long deltaMs = target.toInstant().toEpochMilli() - nowMs;
            if (deltaMs <= 0L) {
                return 0L;
            }
            return Math.min(deltaMs, maxBackoffMs);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Object parseBoundedJson(String safeBody) {
        if (safeBody == null) {
            return null;
        }
        String trimmed = safeBody.trim();
        if (trimmed.isEmpty() || (trimmed.charAt(0) != '{' && trimmed.charAt(0) != '[')) {
            return null;
        }
        try {
            Object parsed = JSON_MAPPER.readValue(trimmed, Object.class);
            if (exceedsDepth(parsed, 1)) {
                return null;
            }
            return parsed;
        } catch (Exception ignored) {
            // Non-JSON or malformed JSON response: omit `json` field without failing HTTP_CALL
            return null;
        }
    }

    private boolean exceedsDepth(Object value, int depth) {
        if (depth > MAX_PARSED_JSON_DEPTH) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                if (exceedsDepth(v, depth + 1)) {
                    return true;
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                if (exceedsDepth(item, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Map<String, String> extractSafeResponseHeaders(
            Map<String, String> responseHeaders,
            List<String> resolvedSecrets
    ) {
        if (responseHeaders == null || responseHeaders.isEmpty()) {
            return Map.of();
        }
        Map<String, String> safe = new LinkedHashMap<>();
        int totalBytes = 0;
        for (Map.Entry<String, String> entry : responseHeaders.entrySet()) {
            if (safe.size() >= MAX_OUTPUT_HEADERS) {
                break;
            }
            String lowerName = entry.getKey().toLowerCase(Locale.ROOT);
            if (!ALLOWED_RESPONSE_HEADERS.contains(lowerName)) {
                continue;
            }
            String safeVal = redactSecrets(entry.getValue(), resolvedSecrets);
            int entryBytes = lowerName.length() + safeVal.length() + 4;
            if (totalBytes + entryBytes > MAX_OUTPUT_HEADERS_BYTES) {
                break;
            }
            totalBytes += entryBytes;
            safe.put(lowerName, safeVal);
        }
        return safe;
    }

    private TaskHandlerResult enforceGovernance(
            Map<String, Object> cfg,
            TaskHandlerContext context,
            String method,
            String resolvedUrl,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> upstreamOutputs,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            long startNanos
    ) {
        if (governanceClient == null) {
            recordGovernanceMetric("UNAVAILABLE");
            recordOutcomeAndError(method, HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", method, null, false,
                    "Governance client unavailable; refusing governed HTTP_CALL");
        }

        String orgKey = hasNonBlankText(cfg.get("orgKey")) ? String.valueOf(cfg.get("orgKey")).trim() : null;
        Long missionId = parseOptionalPositiveLong(cfg.get("missionId"), "missionId");
        Long approvalWaitId = parseOptionalPositiveLong(cfg.get("approvalWaitId"), "approvalWaitId");

        // Pre-secret pass: collect sorted secretRefs and resolve dataflow-only body template
        // without decrypting secrets or transmitting Authorization/header values to orchestrator.
        Set<String> secretRefs = new TreeSet<>();
        Object rawHeaders = cfg.get("headers");
        if (rawHeaders instanceof Map<?, ?> map) {
            for (Object valObj : map.values()) {
                if (valObj != null) {
                    DagDataflowResolver.resolveTemplateString(
                            String.valueOf(valObj), allowedAncestors, upstreamOutputs,
                            executionInput, executionMemory, agentProfile, agentMemory,
                            secretKey -> {
                                secretRefs.add(secretKey);
                                return "{{secret:" + secretKey + "}}";
                            }
                    );
                }
            }
        }
        String preSecretBody = null;
        Object rawBody = cfg.get("body");
        if (rawBody != null) {
            preSecretBody = DagDataflowResolver.resolveTemplateString(
                    String.valueOf(rawBody), allowedAncestors, upstreamOutputs,
                    executionInput, executionMemory, agentProfile, agentMemory,
                    secretKey -> {
                        secretRefs.add(secretKey);
                        return "{{secret:" + secretKey + "}}";
                    }
            );
        }

        HttpGovernanceClient.GovernanceRequest govReq = new HttpGovernanceClient.GovernanceRequest(
                orgKey,
                context.getUserId(),
                missionId,
                context.getWorkflowId(),
                context.getRunExecutionId(),
                context.getTaskKey(),
                context.getGeneration(),
                approvalWaitId,
                method,
                resolvedUrl,
                preSecretBody,
                new ArrayList<>(secretRefs)
        );

        HttpGovernanceClient.GovernanceDecision decision = governanceClient.authorize(govReq);
        if (decision == null) {
            recordGovernanceMetric("ERROR");
            recordOutcomeAndError(method, HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", startNanos, false);
            return failureResult(HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", method, null, false,
                    "Governance returned empty decision; refusing HTTP_CALL");
        }
        if (decision.approvalRequired()) {
            recordGovernanceMetric("APPROVAL_REQUIRED");
            String prompt = hasNonBlankText(decision.safeSummary())
                    ? decision.safeSummary().trim()
                    : "Approval required for HTTP_CALL " + method;
            if (prompt.length() > 1000) {
                prompt = prompt.substring(0, 1000);
            }
            WorkflowExecutionPausedEvent.HumanWaitSpec spec = WorkflowExecutionPausedEvent.HumanWaitSpec.builder()
                    .taskKey(context.getTaskKey())
                    .waitType("APPROVAL")
                    .prompt(prompt)
                    .build();
            return TaskHandlerResult.pauseForHumanWait(spec);
        }
        if (!decision.authorized()) {
            recordGovernanceMetric(decision.unavailable() ? "UNAVAILABLE" : "DENIED");
            recordOutcomeAndError(method, HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", startNanos, false);
            String reason = hasNonBlankText(decision.reason())
                    ? decision.reason()
                    : "Denied by enterprise HTTP governance";
            return failureResult(HttpOutcome.NOT_DISPATCHED, "GOVERNANCE", method, null, false, reason);
        }
        recordGovernanceMetric("AUTHORIZED");
        return null;
    }

    private void recordGovernanceMetric(String outcome) {
        if (executionMetrics != null) {
            executionMetrics.recordHttpGovernance(outcome);
        }
    }

    private static boolean hasNonBlankText(Object value) {
        return value != null && !String.valueOf(value).trim().isEmpty();
    }

    private static Long parseOptionalPositiveLong(Object raw, String fieldName) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            long val = n.longValue();
            if (val <= 0) {
                throw new IllegalArgumentException("HTTP_CALL '" + fieldName + "' must be positive");
            }
            return val;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            long val = Long.parseLong(s);
            if (val <= 0) {
                throw new IllegalArgumentException("HTTP_CALL '" + fieldName + "' must be positive");
            }
            return val;
        } catch (NumberFormatException nfe) {
            throw new IllegalArgumentException("HTTP_CALL '" + fieldName + "' must be a valid integer");
        }
    }

    private String resolveUrl(
            String rawUrl,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> upstreamOutputs,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory
    ) {
        // Secrets are strictly forbidden in URLs; only dataflow placeholders are resolved
        String resolved = DagDataflowResolver.resolveTemplateString(rawUrl, allowedAncestors, upstreamOutputs, executionInput, executionMemory, agentProfile, agentMemory, null);
        if (resolved == null || resolved.isBlank()) {
            throw new IllegalArgumentException("HTTP_CALL resolved URL must not be blank");
        }
        if (resolved.contains("\r") || resolved.contains("\n") || resolved.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("HTTP_CALL resolved URL contains forbidden control characters");
        }
        return resolved.trim();
    }

    private Map<String, String> resolveHeaders(
            Object rawHeaders,
            Long userId,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> upstreamOutputs,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            List<String> resolvedSecrets,
            Set<String> secretBearingHeaders
    ) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (rawHeaders instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() != null ? String.valueOf(entry.getKey()) : "";
                String val = entry.getValue() != null ? String.valueOf(entry.getValue()) : "";
                String resolvedVal = DagDataflowResolver.resolveTemplateString(
                        val,
                        allowedAncestors,
                        upstreamOutputs,
                        executionInput,
                        executionMemory,
                        agentProfile,
                        agentMemory,
                        secretKey -> {
                            secretBearingHeaders.add(key.toLowerCase(Locale.ROOT));
                            return lookupSecret(secretKey, userId, resolvedSecrets);
                        }
                );
                headers.put(key, resolvedVal);
            }
        }
        return headers;
    }

    private String resolveBody(
            Object rawBody,
            Long userId,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> upstreamOutputs,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            List<String> resolvedSecrets,
            AtomicBoolean bodyContainsSecret
    ) {
        if (rawBody == null) {
            return null;
        }
        String text = String.valueOf(rawBody);
        return DagDataflowResolver.resolveTemplateString(
                text,
                allowedAncestors,
                upstreamOutputs,
                executionInput,
                executionMemory,
                agentProfile,
                agentMemory,
                secretKey -> {
                    bodyContainsSecret.set(true);
                    return lookupSecret(secretKey, userId, resolvedSecrets);
                }
        );
    }

    private String lookupSecret(String secretKey, Long userId, List<String> resolvedSecrets) {
        if (secretResolver == null || userId == null) {
            throw new SecretResolutionException("Cannot resolve secret reference '" + secretKey + "': missing user context or secret resolver");
        }
        String value = secretResolver.resolve(userId, secretKey)
                .orElseThrow(() -> new SecretResolutionException("Secret '" + secretKey + "' not found for workflow owner"));
        resolvedSecrets.add(value);
        return value;
    }

    private String redactSecrets(String text, List<String> resolvedSecrets) {
        if (text == null) {
            return "";
        }
        String safe = text;
        for (String secret : resolvedSecrets) {
            if (secret == null || secret.isEmpty()) {
                continue;
            }
            // Literal secret match (always)
            safe = safe.replace(secret, "[REDACTED]");
            if (secret.length() >= 4) {
                // URL-encoded variants (+ and %20 spaces, upper and lower percent-hex)
                String urlPlus = URLEncoder.encode(secret, StandardCharsets.UTF_8);
                String urlPct20 = urlPlus.replace("+", "%20");
                safe = replaceIfDistinct(safe, urlPlus);
                safe = replaceIfDistinct(safe, urlPct20);
                safe = replacePercentHexCaseInsensitive(safe, urlPlus);
                safe = replacePercentHexCaseInsensitive(safe, urlPct20);

                // Base64 / Base64URL variants (padded and unpadded)
                byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
                String b64 = Base64.getEncoder().encodeToString(bytes);
                String b64NoPad = Base64.getEncoder().withoutPadding().encodeToString(bytes);
                String b64Url = Base64.getUrlEncoder().encodeToString(bytes);
                String b64UrlNoPad = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                safe = replaceIfDistinct(safe, b64);
                safe = replaceIfDistinct(safe, b64NoPad);
                safe = replaceIfDistinct(safe, b64Url);
                safe = replaceIfDistinct(safe, b64UrlNoPad);

                // JSON-escaped variants (quotes, backslashes, control chars, optional \/ slash escape)
                try {
                    String jsonQuoted = JSON_MAPPER.writeValueAsString(secret);
                    if (jsonQuoted.length() >= 2) {
                        String jsonEscaped = jsonQuoted.substring(1, jsonQuoted.length() - 1);
                        safe = replaceIfDistinct(safe, jsonEscaped);
                        if (jsonEscaped.contains("/")) {
                            safe = replaceIfDistinct(safe, jsonEscaped.replace("/", "\\/"));
                        }
                    }
                } catch (Exception ignored) {
                    // Never fail redaction on unexpected serialization issue
                }
            }
        }
        return ExecutionObservabilitySanitizer.redactSensitiveText(safe);
    }

    private String replaceIfDistinct(String input, String needle) {
        if (needle == null || needle.length() < 4 || !input.contains(needle)) {
            return input;
        }
        return input.replace(needle, "[REDACTED]");
    }

    private String replacePercentHexCaseInsensitive(String input, String urlEncoded) {
        if (urlEncoded == null || !urlEncoded.contains("%")) {
            return input;
        }
        String lowerHex = lowercasePercentHex(urlEncoded);
        return replaceIfDistinct(input, lowerHex);
    }

    private String lowercasePercentHex(String encoded) {
        char[] chars = encoded.toCharArray();
        for (int i = 0; i + 2 < chars.length; i++) {
            if (chars[i] == '%') {
                chars[i + 1] = Character.toLowerCase(chars[i + 1]);
                chars[i + 2] = Character.toLowerCase(chars[i + 2]);
            }
        }
        return new String(chars);
    }

    private void recordSpanAndMetrics(String method, String host, int statusCode) {
        String statusClass = (statusCode / 100) + "xx";
        if (executionMetrics != null) {
            executionMetrics.recordHttpRequest(method, statusClass);
        }
        Span current = Span.current();
        if (current != null && current.getSpanContext().isValid()) {
            current.setAttribute("http.request.method", method);
            current.setAttribute("server.address", host);
            current.setAttribute("http.response.status_code", statusCode);
        }
    }

    /**
     * Generates a deterministic Idempotency-Key bound to the stable logical execution run
     * (workflowId + runExecutionId + taskKey), NOT the lease-fencing generation.
     * Preserves identical keys across retries, crash recoveries, and pause/resume of the same
     * logical run while generating a fresh key on an explicit user workflow retry.
     */
    private String buildIdempotencyKey(TaskHandlerContext ctx) {
        long wfId = ctx.getWorkflowId() != null ? ctx.getWorkflowId() : 0L;
        String key = ctx.getTaskKey() != null ? ctx.getTaskKey() : "task";
        if (ctx.getRunExecutionId() != null) {
            return "orynx-wf-" + wfId + "-exec-" + ctx.getRunExecutionId() + "-task-" + key;
        }
        return "orynx-wf-" + wfId + "-task-" + key;
    }

    private void closeQuietly(Socket socket, Throwable primaryException) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Throwable closeEx) {
                if (primaryException != null) {
                    primaryException.addSuppressed(closeEx);
                }
            }
        }
    }

    private boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private boolean sameOrigin(SsrfProtectionValidator.ValidatedTarget a, SsrfProtectionValidator.ValidatedTarget b) {
        return a.https() == b.https()
                && a.port() == b.port()
                && a.originalHost().equalsIgnoreCase(b.originalHost());
    }

    private String buildRequestTarget(URI uri) {
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        return uri.getRawQuery() != null ? path + "?" + uri.getRawQuery() : path;
    }

    private String formatHostHeader(SsrfProtectionValidator.ValidatedTarget target) {
        String host = target.originalHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Invalid HTTP Host header");
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Invalid character in HTTP Host header");
            }
        }
        String formattedHost = (host.contains(":") && !(host.startsWith("[") && host.endsWith("]")))
                ? "[" + host + "]"
                : host;
        boolean defaultPort = (target.https() && target.port() == 443) || (!target.https() && target.port() == 80);
        return defaultPort ? formattedHost : formattedHost + ":" + target.port();
    }

    private String sanitizeHeaderToken(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("Invalid HTTP header name");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == ':') {
                throw new IllegalArgumentException("Invalid HTTP header name");
            }
        }
        if (!HTTP_TOKEN_PATTERN.matcher(raw).matches()) {
            throw new IllegalArgumentException("Invalid HTTP header name token");
        }
        return raw;
    }

    private String sanitizeHeaderValue(String raw) {
        if (raw == null) {
            return "";
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7F) {
                throw new IllegalArgumentException("Invalid HTTP header value (control/CRLF injection blocked)");
            }
        }
        return raw;
    }

    private record HttpResponseData(int statusCode, Map<String, String> headers, String body) {}

    private static final class SecretResolutionException extends RuntimeException {
        SecretResolutionException(String message) {
            super(message);
        }
    }

    private static final class ResponseTooLargeException extends RuntimeException {
        ResponseTooLargeException(String message) {
            super(message);
        }
    }
}
