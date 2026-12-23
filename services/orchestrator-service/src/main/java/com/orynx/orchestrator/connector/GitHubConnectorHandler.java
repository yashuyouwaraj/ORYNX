package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

@Component
public class GitHubConnectorHandler implements ConnectorProviderHandler {

    public static final List<String> SUPPORTED_EVENTS = List.of(
            "issues.opened",
            "issues.closed",
            "pull_request.opened",
            "pull_request.closed",
            "push",
            "workflow_run.completed"
    );

    private static final String SIGNATURE_PREFIX = "sha256=";
    private static final String GITHUB_API_BASE = "https://api.github.com";
    private static final Pattern SEGMENT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,100}$");
    private static final Set<String> VALID_REVIEW_EVENTS = Set.of("APPROVE", "REQUEST_CHANGES", "COMMENT");
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public GitHubConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.GITHUB;
    }

    @Override
    public String displayName() {
        return "GitHub";
    }

    @Override
    public DeliveryMode deliveryMode() {
        return DeliveryMode.WEBHOOK;
    }

    @Override
    public List<ConnectorAuthType> supportedAuthTypes() {
        return List.of(ConnectorAuthType.GITHUB_APP, ConnectorAuthType.SIGNING_SECRET);
    }

    @Override
    public List<String> supportedEvents() {
        return SUPPORTED_EVENTS;
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (eventType == null || !SUPPORTED_EVENTS.contains(eventType)) {
            throw new ConnectorValidationException("Unsupported GitHub event type: " + eventType);
        }
        if (config != null) {
            Object repo = config.get("repositoryFullName");
            if (repo != null && !String.valueOf(repo).isBlank()) {
                String repoStr = String.valueOf(repo).trim();
                if (!repoStr.matches("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")) {
                    throw new ConnectorValidationException("repositoryFullName must be in owner/repo format");
                }
            }
        }
    }

    @Override
    public WebhookHandleResult handleWebhook(
            ConnectorSubscription subscription,
            String signingSecret,
            Map<String, String> headers,
            byte[] rawBody
    ) {
        if (rawBody == null || rawBody.length == 0) {
            throw new ConnectorValidationException("Empty GitHub webhook payload");
        }
        String signatureHeader = headerIgnoreCase(headers, "X-Hub-Signature-256");
        verifySignature(signatureHeader, rawBody, signingSecret);

        String deliveryId = headerIgnoreCase(headers, "X-GitHub-Delivery");
        if (deliveryId == null || deliveryId.isBlank()) {
            throw new ConnectorValidationException("Missing X-GitHub-Delivery header");
        }
        String githubEvent = headerIgnoreCase(headers, "X-GitHub-Event");
        if (githubEvent == null || githubEvent.isBlank()) {
            throw new ConnectorValidationException("Missing X-GitHub-Event header");
        }

        if ("ping".equalsIgnoreCase(githubEvent.trim())) {
            return new WebhookHandleResult(true, "{\"ok\":true,\"event\":\"ping\"}", false, "GitHub ping acknowledged", null);
        }

        Map<String, Object> payload = parseJson(rawBody);
        String resolvedEvent = resolveCompositeEvent(githubEvent.trim().toLowerCase(Locale.ROOT), payload);
        if (!subscription.getEventType().equals(resolvedEvent)) {
            return new WebhookHandleResult(false, null, false,
                    "Event '" + resolvedEvent + "' does not match subscription '" + subscription.getEventType() + "'", null);
        }

        Map<String, Object> config = parseConfig(subscription.getConfigJson());
        String repoFullName = extractRepositoryFullName(payload);
        String configuredRepo = stringVal(config.get("repositoryFullName"));
        if (configuredRepo != null && !configuredRepo.isBlank()
                && (repoFullName == null || !configuredRepo.trim().equalsIgnoreCase(repoFullName))) {
            return new WebhookHandleResult(false, null, false,
                    "Repository '" + repoFullName + "' filtered out", null);
        }

        String configuredBranch = stringVal(config.get("branch"));
        if ("push".equals(resolvedEvent) && configuredBranch != null && !configuredBranch.isBlank()) {
            String ref = stringVal(payload.get("ref"));
            String expectedRef = configuredBranch.startsWith("refs/") ? configuredBranch : "refs/heads/" + configuredBranch.trim();
            if (!expectedRef.equals(ref)) {
                return new WebhookHandleResult(false, null, false, "Branch ref '" + ref + "' filtered out", null);
            }
        }

        Map<String, Object> normalized = normalizePayload(resolvedEvent, deliveryId.trim(), repoFullName, payload);
        return new WebhookHandleResult(false, null, true, null,
                new NormalizedEvent(deliveryId.trim(), resolvedEvent, normalized));
    }

    public void verifySignature(String signatureHeader, byte[] rawBody, String signingSecret) {
        if (signingSecret == null || signingSecret.isBlank()) {
            throw new ConnectorUnauthorizedException("GitHub signing secret is not configured");
        }
        if (signatureHeader == null || !signatureHeader.startsWith(SIGNATURE_PREFIX)) {
            throw new ConnectorUnauthorizedException("Missing or malformed X-Hub-Signature-256 header");
        }
        String providedHex = signatureHeader.substring(SIGNATURE_PREFIX.length()).trim().toLowerCase(Locale.ROOT);
        String expectedHex = computeHmacSha256Hex(signingSecret, rawBody);
        if (!MessageDigest.isEqual(
                providedHex.getBytes(StandardCharsets.UTF_8),
                expectedHex.getBytes(StandardCharsets.UTF_8))) {
            throw new ConnectorUnauthorizedException("Invalid GitHub webhook signature");
        }
    }

    static String computeHmacSha256Hex(String secret, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }

    static String resolveCompositeEvent(String githubEvent, Map<String, Object> payload) {
        String action = stringVal(payload.get("action"));
        return switch (githubEvent) {
            case "issues" -> action != null ? "issues." + action.trim().toLowerCase(Locale.ROOT) : "issues";
            case "pull_request" -> action != null ? "pull_request." + action.trim().toLowerCase(Locale.ROOT) : "pull_request";
            case "workflow_run" -> action != null ? "workflow_run." + action.trim().toLowerCase(Locale.ROOT) : "workflow_run";
            case "push" -> "push";
            default -> action != null ? githubEvent + "." + action.trim().toLowerCase(Locale.ROOT) : githubEvent;
        };
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> normalizePayload(
            String eventType,
            String deliveryId,
            String repoFullName,
            Map<String, Object> payload
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GITHUB");
        out.put("eventType", eventType);
        out.put("deliveryId", deliveryId);
        out.put("repository", repoFullName);
        out.put("receivedAt", Instant.now().toString());

        Object senderObj = payload.get("sender");
        if (senderObj instanceof Map<?, ?> sender) {
            out.put("sender", Map.of(
                    "login", Objects.toString(sender.get("login"), ""),
                    "id", sender.get("id") != null ? sender.get("id") : 0
            ));
        }

        if (eventType.startsWith("issues.") && payload.get("issue") instanceof Map<?, ?> issue) {
            Map<String, Object> issueMap = new LinkedHashMap<>();
            issueMap.put("id", issue.get("id"));
            issueMap.put("number", issue.get("number"));
            issueMap.put("title", issue.get("title"));
            issueMap.put("state", issue.get("state"));
            issueMap.put("htmlUrl", issue.get("html_url"));
            issueMap.put("body", issue.get("body"));
            out.put("issue", issueMap);
        } else if (eventType.startsWith("pull_request.") && payload.get("pull_request") instanceof Map<?, ?> pr) {
            boolean merged = Boolean.TRUE.equals(pr.get("merged"));
            Map<String, Object> prMap = new LinkedHashMap<>();
            prMap.put("id", pr.get("id"));
            prMap.put("number", pr.get("number"));
            prMap.put("title", pr.get("title"));
            prMap.put("state", pr.get("state"));
            prMap.put("merged", merged);
            prMap.put("mergedAt", pr.get("merged_at"));
            if (pr.get("merged_by") instanceof Map<?, ?> mergedBy) {
                prMap.put("mergedBy", mergedBy.get("login"));
            } else {
                prMap.put("mergedBy", null);
            }
            prMap.put("htmlUrl", pr.get("html_url"));
            if (pr.get("head") instanceof Map<?, ?> head) {
                prMap.put("headRef", head.get("ref"));
                prMap.put("headSha", head.get("sha"));
            }
            if (pr.get("base") instanceof Map<?, ?> base) {
                prMap.put("baseRef", base.get("ref"));
            }
            out.put("pullRequest", prMap);
        } else if ("push".equals(eventType)) {
            out.put("ref", payload.get("ref"));
            out.put("before", payload.get("before"));
            out.put("after", payload.get("after"));
            out.put("compareUrl", payload.get("compare"));
            out.put("commits", payload.get("commits") instanceof List<?> c ? c : List.of());
        } else if ("workflow_run.completed".equals(eventType) && payload.get("workflow_run") instanceof Map<?, ?> run) {
            Map<String, Object> runMap = new LinkedHashMap<>();
            runMap.put("id", run.get("id"));
            runMap.put("name", run.get("name"));
            runMap.put("status", run.get("status"));
            runMap.put("conclusion", run.get("conclusion"));
            runMap.put("headBranch", run.get("head_branch"));
            runMap.put("headSha", run.get("head_sha"));
            runMap.put("htmlUrl", run.get("html_url"));
            out.put("workflowRun", runMap);
        }
        return out;
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> config = parseConfig(subscription.getConfigJson());
        String repo = stringVal(config.get("repositoryFullName"));
        if (repo == null || repo.isBlank()) repo = "orynx/sample-repo";

        Map<String, Object> base = new LinkedHashMap<>();
        base.put("provider", "GITHUB");
        base.put("eventType", subscription.getEventType());
        base.put("deliveryId", "test-gh-" + UUID.randomUUID().toString().substring(0, 8));
        base.put("repository", repo);
        base.put("testEvent", true);
        base.put("receivedAt", Instant.now().toString());
        switch (subscription.getEventType()) {
            case "issues.opened", "issues.closed" -> base.put("issue", Map.of(
                    "number", 42,
                    "title", "Sample GitHub issue",
                    "state", "issues.closed".equals(subscription.getEventType()) ? "closed" : "open"
            ));
            case "pull_request.opened", "pull_request.closed" -> base.put("pullRequest", Map.of(
                    "number", 108,
                    "title", "Sample Pull Request",
                    "state", "pull_request.closed".equals(subscription.getEventType()) ? "closed" : "open",
                    "merged", "pull_request.closed".equals(subscription.getEventType())
            ));
            case "push" -> {
                base.put("ref", "refs/heads/main");
                base.put("after", "000000000000000000000000000000000000dead");
            }
            case "workflow_run.completed" -> base.put("workflowRun", Map.of(
                    "id", 9001,
                    "name", "CI Build",
                    "status", "completed",
                    "conclusion", "success"
            ));
        }
        if (sampleOverrides != null) {
            base.putAll(sampleOverrides);
        }
        return base;
    }

    public Map<String, Object> createIssue(String token, Map<String, Object> params) {
        String owner = requireValidSegment(params.get("owner"), "owner");
        String repo = requireValidSegment(params.get("repo"), "repo");
        String title = requireNonBlank(params.get("title"), "title", 256);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        String body = stringVal(params.get("body"));
        if (body != null && !body.isBlank()) payload.put("body", body);
        List<String> labels = parseStringList(params.get("labels"));
        if (!labels.isEmpty()) payload.put("labels", labels);
        List<String> assignees = parseStringList(params.get("assignees"));
        if (!assignees.isEmpty()) payload.put("assignees", assignees);

        String url = GITHUB_API_BASE + "/repos/" + encode(owner) + "/" + encode(repo) + "/issues";
        Map<String, Object> resp = postGitHubObject(url, payload, token);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GITHUB");
        out.put("operation", "GITHUB_CREATE_ISSUE");
        out.put("repository", owner + "/" + repo);
        out.put("issueNumber", resp.get("number"));
        out.put("issueId", resp.get("id"));
        out.put("htmlUrl", resp.get("html_url"));
        out.put("state", resp.get("state"));
        out.put("createdAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> commentIssue(String token, Map<String, Object> params) {
        String owner = requireValidSegment(params.get("owner"), "owner");
        String repo = requireValidSegment(params.get("repo"), "repo");
        long issueNumber = requirePositiveNumber(params.get("issueNumber"), "issueNumber");
        String body = requireNonBlank(params.get("body"), "body", 65_536);

        String url = GITHUB_API_BASE + "/repos/" + encode(owner) + "/" + encode(repo)
                + "/issues/" + issueNumber + "/comments";
        Map<String, Object> resp = postGitHubObject(url, Map.of("body", body), token);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GITHUB");
        out.put("operation", "GITHUB_COMMENT_ISSUE");
        out.put("repository", owner + "/" + repo);
        out.put("issueNumber", issueNumber);
        out.put("commentId", resp.get("id"));
        out.put("htmlUrl", resp.get("html_url"));
        out.put("createdAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> addLabels(String token, Map<String, Object> params) {
        String owner = requireValidSegment(params.get("owner"), "owner");
        String repo = requireValidSegment(params.get("repo"), "repo");
        long issueNumber = requirePositiveNumber(params.get("issueNumber"), "issueNumber");
        List<String> labels = parseStringList(params.get("labels"));
        if (labels.isEmpty()) {
            throw new ConnectorValidationException("At least one label is required");
        }

        String url = GITHUB_API_BASE + "/repos/" + encode(owner) + "/" + encode(repo)
                + "/issues/" + issueNumber + "/labels";
        HttpResponse<String> response = sendGitHubPost(url, Map.of("labels", labels), token);
        List<String> updatedLabels = new ArrayList<>();
        try {
            List<Map<String, Object>> parsed = JSON_MAPPER.readValue(response.body(), LIST_MAP_TYPE);
            for (Map<String, Object> item : parsed) {
                Object name = item.get("name");
                if (name != null) updatedLabels.add(String.valueOf(name));
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse GitHub labels response: " + e.getMessage(), e);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GITHUB");
        out.put("operation", "GITHUB_ADD_LABELS");
        out.put("repository", owner + "/" + repo);
        out.put("issueNumber", issueNumber);
        out.put("labels", updatedLabels);
        out.put("updatedAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> createPullRequestReview(String token, Map<String, Object> params) {
        String owner = requireValidSegment(params.get("owner"), "owner");
        String repo = requireValidSegment(params.get("repo"), "repo");
        long pullNumber = requirePositiveNumber(params.get("pullNumber"), "pullNumber");
        String event = requireNonBlank(params.get("event"), "event", 32).toUpperCase(Locale.ROOT);
        if (!VALID_REVIEW_EVENTS.contains(event)) {
            throw new ConnectorValidationException("Invalid PR review event: " + event + " (expected APPROVE, REQUEST_CHANGES, or COMMENT)");
        }
        String body = stringVal(params.get("body"));
        if (("REQUEST_CHANGES".equals(event) || "COMMENT".equals(event)) && (body == null || body.isBlank())) {
            throw new ConnectorValidationException("body is required for PR review event " + event);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", event);
        if (body != null && !body.isBlank()) payload.put("body", body);

        String url = GITHUB_API_BASE + "/repos/" + encode(owner) + "/" + encode(repo)
                + "/pulls/" + pullNumber + "/reviews";
        Map<String, Object> resp = postGitHubObject(url, payload, token);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GITHUB");
        out.put("operation", "GITHUB_CREATE_PULL_REQUEST_REVIEW");
        out.put("repository", owner + "/" + repo);
        out.put("pullNumber", pullNumber);
        out.put("reviewId", resp.get("id"));
        out.put("state", resp.get("state"));
        out.put("htmlUrl", resp.get("html_url"));
        out.put("submittedAt", Instant.now().toString());
        return out;
    }

    private Map<String, Object> postGitHubObject(String url, Map<String, Object> body, String token) {
        HttpResponse<String> response = sendGitHubPost(url, body, token);
        try {
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse GitHub API response: " + e.getMessage(), e);
        }
    }

    private HttpResponse<String> sendGitHubPost(String url, Map<String, Object> body, String token) {
        if (token == null || token.isBlank()) {
            throw new ConnectorUnauthorizedException("GitHub access token is missing");
        }
        try {
            String json = JSON_MAPPER.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            int status = response.statusCode();
            if (status == 401) {
                throw new ConnectorUnauthorizedException("GitHub API returned 401 Unauthorized (invalid/expired/revoked token)");
            }
            if (status == 403) {
                String remaining = response.headers().firstValue("X-RateLimit-Remaining").orElse("");
                String retryAfter = response.headers().firstValue("Retry-After").orElse("");
                String respBody = response.body() != null ? response.body().toLowerCase(Locale.ROOT) : "";
                if ("0".equals(remaining) || !retryAfter.isBlank() || respBody.contains("rate limit")) {
                    throw new RuntimeException("GitHub API rate limited (403), Retry-After="
                            + (retryAfter.isBlank() ? "unknown" : retryAfter));
                }
                throw new ConnectorUnauthorizedException("GitHub API returned 403 Forbidden (insufficient token permissions)");
            }
            if (status == 429) {
                String retryAfter = response.headers().firstValue("Retry-After").orElse("unknown");
                throw new RuntimeException("GitHub API rate limited (429), Retry-After=" + retryAfter);
            }
            if (status == 404) {
                throw new ConnectorNotFoundException("GitHub repository or resource not found (404)");
            }
            if (status == 400 || status == 422) {
                throw new ConnectorValidationException("GitHub API rejected request (HTTP " + status + ")");
            }
            if (status < 200 || status >= 300) {
                throw new RuntimeException("GitHub API transient error HTTP " + status);
            }
            return response;
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("GitHub API request failed: " + e.getMessage(), e);
        }
    }

    private static String requireValidSegment(Object raw, String field) {
        String val = stringVal(raw);
        if (val == null || val.isBlank()) {
            throw new ConnectorValidationException(field + " is required");
        }
        String trimmed = val.trim();
        if (".".equals(trimmed) || "..".equals(trimmed) || !SEGMENT_PATTERN.matcher(trimmed).matches()) {
            throw new ConnectorValidationException("Invalid GitHub " + field + " format: " + trimmed);
        }
        return trimmed;
    }

    private static String requireNonBlank(Object raw, String field, int maxLen) {
        String val = stringVal(raw);
        if (val == null || val.isBlank()) {
            throw new ConnectorValidationException(field + " is required");
        }
        String trimmed = val.trim();
        if (trimmed.length() > maxLen) {
            throw new ConnectorValidationException(field + " must not exceed " + maxLen + " characters");
        }
        return trimmed;
    }

    private static long requirePositiveNumber(Object raw, String field) {
        if (raw instanceof Number n && n.longValue() > 0) {
            return n.longValue();
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                long parsed = Long.parseLong(s.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {}
        }
        throw new ConnectorValidationException(field + " must be a positive integer");
    }

    private static List<String> parseStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) out.add(part.trim());
            }
        }
        return out;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String extractRepositoryFullName(Map<String, Object> payload) {
        if (payload.get("repository") instanceof Map<?, ?> repo) {
            return stringVal(repo.get("full_name"));
        }
        return null;
    }

    private static Map<String, Object> parseJson(byte[] rawBody) {
        try {
            return JSON_MAPPER.readValue(rawBody, MAP_TYPE);
        } catch (Exception e) {
            throw new ConnectorValidationException("Invalid GitHub JSON payload");
        }
    }

    private static Map<String, Object> parseConfig(String configJson) {
        if (configJson == null || configJson.isBlank()) return Map.of();
        try {
            return JSON_MAPPER.readValue(configJson, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String headerIgnoreCase(Map<String, String> headers, String key) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String stringVal(Object value) {
        return value != null ? String.valueOf(value) : null;
    }
}
