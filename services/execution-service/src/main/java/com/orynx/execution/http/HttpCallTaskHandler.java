package com.orynx.execution.http;

import com.orynx.execution.observability.ExecutionMetrics;
import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import com.orynx.execution.secrets.SecretResolver;
import com.orynx.execution.handler.TaskHandler;
import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import io.opentelemetry.api.trace.Span;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;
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
    private static final int MAX_CONCURRENT_HTTP_CALLS = 32;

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
    private final Semaphore connectionLimiter = new Semaphore(MAX_CONCURRENT_HTTP_CALLS);

    @Autowired(required = false)
    private ExecutionMetrics executionMetrics;

    @Autowired
    public HttpCallTaskHandler(
            SsrfProtectionValidator ssrfValidator,
            HttpExecutionProperties properties,
            @Autowired(required = false) SecretResolver secretResolver
    ) {
        this(ssrfValidator, properties, secretResolver, DEFAULT_SOCKET_CONNECTOR);
    }

    HttpCallTaskHandler(
            SsrfProtectionValidator ssrfValidator,
            HttpExecutionProperties properties,
            SecretResolver secretResolver,
            SocketConnector socketConnector
    ) {
        this.ssrfValidator = ssrfValidator;
        this.properties = properties != null ? properties : new HttpExecutionProperties();
        this.secretResolver = secretResolver;
        this.socketConnector = socketConnector != null ? socketConnector : DEFAULT_SOCKET_CONNECTOR;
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
        try {
            Map<String, String> headers = resolveHeaders(
                    cfg.get("headers"), context.getUserId(), resolvedSecrets, secretBearingHeaders);
            String body = resolveBody(cfg.get("body"), context.getUserId(), resolvedSecrets);

            // Deterministic Idempotency-Key for at-least-once safety unless caller provided one
            boolean hasIdempotencyKey = headers.keySet().stream()
                    .anyMatch(k -> k.equalsIgnoreCase("Idempotency-Key"));
            if (!hasIdempotencyKey) {
                headers.put("Idempotency-Key", buildIdempotencyKey(context));
            }

            if (!connectionLimiter.tryAcquire()) {
                return TaskHandlerResult.failed("HTTP_CALL outbound concurrency pool saturated");
            }

            try {
                return executeWithRedirects(method, rawUrl, headers, secretBearingHeaders, body, context, resolvedSecrets);
            } finally {
                connectionLimiter.release();
            }
        } catch (SsrfViolationException ssrf) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpSsrfBlocked();
            }
            return TaskHandlerResult.nonRetryableFailed("SSRF policy violation: " + redactSecrets(ssrf.getMessage(), resolvedSecrets));
        } catch (SecretResolutionException sre) {
            return TaskHandlerResult.nonRetryableFailed(redactSecrets(sre.getMessage(), resolvedSecrets));
        } catch (SocketTimeoutException ste) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(method, "ERROR");
            }
            return TaskHandlerResult.failed("HTTP_CALL timed out");
        } catch (IOException ioe) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(method, "ERROR");
            }
            return TaskHandlerResult.failed("HTTP_CALL network error: " + redactSecrets(ioe.getMessage(), resolvedSecrets));
        } catch (Exception ex) {
            if (executionMetrics != null) {
                executionMetrics.recordHttpRequest(method, "ERROR");
            }
            return TaskHandlerResult.nonRetryableFailed(redactSecrets(ex.getMessage(), resolvedSecrets));
        }
    }

    private TaskHandlerResult executeWithRedirects(
            String method,
            String initialUrl,
            Map<String, String> originalHeaders,
            Set<String> secretBearingHeaders,
            String body,
            TaskHandlerContext context,
            List<String> resolvedSecrets
    ) throws IOException {
        int maxRedirects = Math.max(0, properties.getMaxRedirects());
        SsrfProtectionValidator.ValidatedTarget target = ssrfValidator.validateUrl(initialUrl);
        Map<String, String> currentHeaders = new LinkedHashMap<>(originalHeaders);
        String currentMethod = method;
        String currentBody = body;

        long deadlineMs = System.currentTimeMillis() + Math.max(500L, context.getTimeoutMs() > 0 ? context.getTimeoutMs() : 30_000L);

        for (int hop = 0; hop <= maxRedirects; hop++) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 0) {
                throw new SocketTimeoutException("Total HTTP_CALL execution deadline exceeded");
            }

            HttpResponseData response = sendPinnedRequest(target, currentMethod, currentHeaders, currentBody, remainingMs);
            int status = response.statusCode();
            recordSpanAndMetrics(currentMethod, target.originalHost(), status);

            if (isRedirect(status)) {
                if (hop == maxRedirects) {
                    return TaskHandlerResult.nonRetryableFailed("HTTP_CALL exceeded maximum redirect limit of " + maxRedirects);
                }
                String location = response.headers().get("location");
                SsrfProtectionValidator.ValidatedTarget nextTarget = ssrfValidator.validateRedirect(target.uri(), location);

                // Strip standard auth headers AND any custom header carrying resolved secrets on cross-origin redirects
                if (!sameOrigin(target, nextTarget)) {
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
                }
                target = nextTarget;
                continue;
            }

            return classifyResponse(status, response.body(), resolvedSecrets);
        }

        return TaskHandlerResult.nonRetryableFailed("HTTP_CALL exceeded maximum redirect limit");
    }

    private HttpResponseData sendPinnedRequest(
            SsrfProtectionValidator.ValidatedTarget target,
            String method,
            Map<String, String> headers,
            String body,
            long remainingMs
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

            OutputStream out = socket.getOutputStream();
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
        while ((line = readLine(bin)) != null && !line.isEmpty()) {
            if (++headerCount > 128) {
                throw new IOException("Response exceeded maximum header count");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                respHeaders.put(name, val);
            }
        }

        byte[] bodyBytes;
        String transferEncoding = respHeaders.getOrDefault("transfer-encoding", "");
        if (transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            bodyBytes = readChunkedBody(bin, maxResponseBytes);
        } else {
            bodyBytes = readFixedOrEofBody(bin, respHeaders.get("content-length"), maxResponseBytes);
        }

        return new HttpResponseData(statusCode, respHeaders, new String(bodyBytes, StandardCharsets.UTF_8));
    }

    private byte[] readFixedOrEofBody(InputStream in, String contentLengthHeader, int maxBytes) throws IOException {
        long declared = -1L;
        if (contentLengthHeader != null) {
            try {
                declared = Long.parseLong(contentLengthHeader.trim());
            } catch (NumberFormatException nfe) {
                throw new IOException("Invalid Content-Length header");
            }
            if (declared < 0) {
                throw new IOException("Negative Content-Length header");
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
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                throw new IOException("Truncated HTTP chunked response");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            if (hex.isEmpty()) {
                continue;
            }
            if (hex.startsWith("-") || hex.startsWith("+")) {
                throw new IOException("Invalid signed HTTP chunk size");
            }
            long chunkSize;
            try {
                chunkSize = Long.parseLong(hex, 16);
            } catch (NumberFormatException nfe) {
                throw new IOException("Malformed HTTP chunk size");
            }
            if (chunkSize < 0) {
                throw new IOException("Negative HTTP chunk size");
            }
            if (chunkSize == 0) {
                break;
            }
            if (chunkSize > maxBytes || total + chunkSize > maxBytes) {
                throw new ResponseTooLargeException("HTTP chunked response body exceeds maximum limit of " + maxBytes + " bytes");
            }
            byte[] chunk = in.readNBytes((int) chunkSize);
            if (chunk.length < chunkSize) {
                throw new IOException("Truncated HTTP chunked response");
            }
            baos.write(chunk);
            total += chunk.length;
            readLine(in); // trailing CRLF
        }
        return baos.toByteArray();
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

    private TaskHandlerResult classifyResponse(int statusCode, String body, List<String> resolvedSecrets) {
        if (statusCode >= 200 && statusCode < 300) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("statusCode", statusCode);
            out.put("body", redactSecrets(body, resolvedSecrets));
            return TaskHandlerResult.ok(out);
        }
        if (statusCode == 408 || statusCode == 429 || statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504) {
            return TaskHandlerResult.failed("HTTP_CALL failed with retryable status " + statusCode);
        }
        return TaskHandlerResult.nonRetryableFailed("HTTP_CALL failed with non-retryable status " + statusCode);
    }

    private Map<String, String> resolveHeaders(
            Object rawHeaders,
            Long userId,
            List<String> resolvedSecrets,
            Set<String> secretBearingHeaders
    ) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (rawHeaders instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                String val = entry.getValue() != null ? String.valueOf(entry.getValue()) : "";
                if (val.contains("{{secret:")) {
                    secretBearingHeaders.add(key.toLowerCase(Locale.ROOT));
                }
                headers.put(key, substituteSecrets(val, userId, resolvedSecrets));
            }
        }
        return headers;
    }

    private String resolveBody(Object rawBody, Long userId, List<String> resolvedSecrets) {
        if (rawBody == null) {
            return null;
        }
        String text = String.valueOf(rawBody);
        return substituteSecrets(text, userId, resolvedSecrets);
    }

    private String substituteSecrets(String input, Long userId, List<String> resolvedSecrets) {
        if (input == null || !input.contains("{{secret:")) {
            return input;
        }
        Matcher matcher = SECRET_PLACEHOLDER.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String secretKey = matcher.group(1);
            if (secretResolver == null || userId == null) {
                throw new SecretResolutionException("Cannot resolve secret reference '" + secretKey + "': missing user context or secret resolver");
            }
            String value = secretResolver.resolve(userId, secretKey)
                    .orElseThrow(() -> new SecretResolutionException("Secret '" + secretKey + "' not found for workflow owner"));
            resolvedSecrets.add(value);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private String redactSecrets(String text, List<String> resolvedSecrets) {
        if (text == null) {
            return "";
        }
        String safe = text;
        for (String secret : resolvedSecrets) {
            if (secret != null && !secret.isEmpty()) {
                safe = safe.replace(secret, "[REDACTED]");
            }
        }
        return ExecutionObservabilitySanitizer.redactSensitiveText(safe);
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
        boolean defaultPort = (target.https() && target.port() == 443) || (!target.https() && target.port() == 80);
        return defaultPort ? target.originalHost() : target.originalHost() + ":" + target.port();
    }

    private String sanitizeHeaderToken(String raw) {
        if (raw == null || raw.contains("\r") || raw.contains("\n") || raw.contains(":")) {
            throw new IllegalArgumentException("Invalid HTTP header name");
        }
        return raw.trim();
    }

    private String sanitizeHeaderValue(String raw) {
        if (raw == null) {
            return "";
        }
        if (raw.contains("\r") || raw.contains("\n")) {
            throw new IllegalArgumentException("Invalid HTTP header value (CRLF injection blocked)");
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
