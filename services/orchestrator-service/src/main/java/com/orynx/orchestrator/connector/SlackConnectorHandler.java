package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Slack Events API & Slash Command connector handler.
 * Selected over Telegram for enterprise workspace alignment, standard HMAC-SHA256
 * X-Slack-Signature verification with replay window protection, and URL verification support.
 */
@Component
public class SlackConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_MESSAGE_RECEIVED = "slack.message.received";
    public static final String EVENT_COMMAND_RECEIVED = "slack.command.received";
    private static final String SLACK_API_BASE = "https://slack.com/api";
    private static final Pattern CHANNEL_PATTERN = Pattern.compile("^[CDG][A-Z0-9]{6,20}$");
    private static final Pattern TS_PATTERN = Pattern.compile("^\\d{9,12}\\.\\d{4,8}$");
    private static final Pattern EMOJI_PATTERN = Pattern.compile("^[a-z0-9_+.-]{1,64}$");
    private static final int MAX_TEXT_LENGTH = 40_000;
    private static final long REPLAY_WINDOW_SECONDS = 300L;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public SlackConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.SLACK;
    }

    @Override
    public String displayName() {
        return "Slack";
    }

    @Override
    public DeliveryMode deliveryMode() {
        return DeliveryMode.WEBHOOK;
    }

    @Override
    public List<ConnectorAuthType> supportedAuthTypes() {
        return List.of(ConnectorAuthType.SIGNING_SECRET, ConnectorAuthType.BOT_TOKEN);
    }

    @Override
    public List<String> supportedEvents() {
        return List.of(EVENT_MESSAGE_RECEIVED, EVENT_COMMAND_RECEIVED);
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (!EVENT_MESSAGE_RECEIVED.equals(eventType) && !EVENT_COMMAND_RECEIVED.equals(eventType)) {
            throw new ConnectorValidationException("Unsupported Slack event type: " + eventType);
        }
        if (EVENT_COMMAND_RECEIVED.equals(eventType) && config != null) {
            String cmd = stringVal(config.get("commandName"));
            if (cmd != null && !cmd.isBlank() && !cmd.trim().startsWith("/")) {
                throw new ConnectorValidationException("Slack commandName must start with '/'");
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
            throw new ConnectorValidationException("Empty Slack webhook payload");
        }
        String timestampHeader = headerIgnoreCase(headers, "X-Slack-Request-Timestamp");
        String signatureHeader = headerIgnoreCase(headers, "X-Slack-Signature");
        verifySignature(signatureHeader, timestampHeader, rawBody, signingSecret);

        String contentType = Objects.toString(headerIgnoreCase(headers, "Content-Type"), "").toLowerCase(Locale.ROOT);
        Map<String, Object> config = parseJson(subscription.getConfigJson());

        if (contentType.contains("application/x-www-form-urlencoded")) {
            return handleSlashCommand(subscription, config, rawBody);
        }

        Map<String, Object> payload = parseJsonBytes(rawBody);
        String type = stringVal(payload.get("type"));
        if ("url_verification".equals(type)) {
            String challenge = Objects.toString(payload.get("challenge"), "");
            String body = writeJson(Map.of("challenge", challenge));
            return new WebhookHandleResult(true, body, false, "Slack url_verification challenge", null);
        }

        if (!EVENT_MESSAGE_RECEIVED.equals(subscription.getEventType())) {
            return new WebhookHandleResult(false, null, false, "Subscription is not configured for Slack messages", null);
        }

        Object eventObj = payload.get("event");
        if (!(eventObj instanceof Map<?, ?> eventMap)) {
            throw new ConnectorValidationException("Missing Slack event object");
        }
        String innerType = stringVal(eventMap.get("type"));
        if (!"message".equals(innerType) && !"app_mention".equals(innerType)) {
            return new WebhookHandleResult(false, null, false, "Ignored Slack inner event: " + innerType, null);
        }
        if (eventMap.get("bot_id") != null) {
            return new WebhookHandleResult(false, null, false, "Ignored bot-authored Slack message", null);
        }

        String channelId = stringVal(eventMap.get("channel"));
        String configuredChannel = stringVal(config.get("channelId"));
        if (configuredChannel != null && !configuredChannel.isBlank()
                && !configuredChannel.trim().equals(channelId)) {
            return new WebhookHandleResult(false, null, false, "Slack channel filtered out", null);
        }

        String text = Objects.toString(eventMap.get("text"), "");
        String textPrefix = stringVal(config.get("textPrefix"));
        if (textPrefix != null && !textPrefix.isBlank() && !text.startsWith(textPrefix)) {
            return new WebhookHandleResult(false, null, false, "Slack text prefix filtered out", null);
        }

        String eventId = stringVal(payload.get("event_id"));
        if (eventId == null || eventId.isBlank()) {
            eventId = "slack-msg-" + Objects.toString(eventMap.get("ts"), UUID.randomUUID().toString());
        }

        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("provider", "SLACK");
        normalized.put("eventType", EVENT_MESSAGE_RECEIVED);
        normalized.put("eventId", eventId);
        normalized.put("teamId", payload.get("team_id"));
        normalized.put("channelId", channelId);
        normalized.put("userId", eventMap.get("user"));
        normalized.put("text", text);
        normalized.put("ts", eventMap.get("ts"));
        normalized.put("threadTs", eventMap.get("thread_ts"));
        normalized.put("receivedAt", Instant.now().toString());

        return new WebhookHandleResult(false, null, true, null,
                new NormalizedEvent(eventId, EVENT_MESSAGE_RECEIVED, normalized));
    }

    private WebhookHandleResult handleSlashCommand(
            ConnectorSubscription subscription,
            Map<String, Object> config,
            byte[] rawBody
    ) {
        if (!EVENT_COMMAND_RECEIVED.equals(subscription.getEventType())) {
            return new WebhookHandleResult(false, null, false, "Subscription is not configured for Slack slash commands", null);
        }
        Map<String, String> form = parseForm(new String(rawBody, StandardCharsets.UTF_8));
        String command = form.getOrDefault("command", "");
        String configuredCommand = stringVal(config.get("commandName"));
        if (configuredCommand != null && !configuredCommand.isBlank() && !configuredCommand.trim().equals(command)) {
            return new WebhookHandleResult(false, null, false, "Slack command filtered out", null);
        }
        String channelId = form.get("channel_id");
        String configuredChannel = stringVal(config.get("channelId"));
        if (configuredChannel != null && !configuredChannel.isBlank() && !configuredChannel.trim().equals(channelId)) {
            return new WebhookHandleResult(false, null, false, "Slack channel filtered out", null);
        }
        String triggerId = form.getOrDefault("trigger_id", UUID.randomUUID().toString());
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("provider", "SLACK");
        normalized.put("eventType", EVENT_COMMAND_RECEIVED);
        normalized.put("eventId", triggerId);
        normalized.put("teamId", form.get("team_id"));
        normalized.put("channelId", channelId);
        normalized.put("userId", form.get("user_id"));
        normalized.put("command", command);
        normalized.put("text", form.getOrDefault("text", ""));
        normalized.put("responseUrl", form.get("response_url"));
        normalized.put("receivedAt", Instant.now().toString());
        return new WebhookHandleResult(false, null, true, null,
                new NormalizedEvent(triggerId, EVENT_COMMAND_RECEIVED, normalized));
    }

    public void verifySignature(String signatureHeader, String timestampHeader, byte[] rawBody, String signingSecret) {
        if (signingSecret == null || signingSecret.isBlank()) {
            throw new ConnectorUnauthorizedException("Slack signing secret is not configured");
        }
        if (timestampHeader == null || timestampHeader.isBlank() || signatureHeader == null || !signatureHeader.startsWith("v0=")) {
            throw new ConnectorUnauthorizedException("Missing or malformed Slack signature headers");
        }
        long ts;
        try {
            ts = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            throw new ConnectorUnauthorizedException("Invalid X-Slack-Request-Timestamp");
        }
        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - ts) > REPLAY_WINDOW_SECONDS) {
            throw new ConnectorUnauthorizedException("Slack request timestamp outside replay window");
        }
        String baseString = "v0:" + ts + ":" + new String(rawBody, StandardCharsets.UTF_8);
        String expected = "v0=" + computeHmacSha256Hex(signingSecret, baseString.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(
                signatureHeader.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                expected.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            throw new ConnectorUnauthorizedException("Invalid Slack webhook signature");
        }
    }

    static String computeHmacSha256Hex(String secret, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute Slack HMAC", e);
        }
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "SLACK");
        out.put("eventType", subscription.getEventType());
        out.put("eventId", "Ev-test-" + UUID.randomUUID().toString().substring(0, 8));
        out.put("teamId", "T01234567");
        out.put("channelId", Objects.toString(config.get("channelId"), "C01234567"));
        out.put("userId", "U01234567");
        if (EVENT_COMMAND_RECEIVED.equals(subscription.getEventType())) {
            out.put("command", Objects.toString(config.get("commandName"), "/orynx"));
            out.put("text", "run daily-sync");
        } else {
            out.put("text", Objects.toString(config.get("textPrefix"), "") + "Sample Slack message");
        }
        out.put("testEvent", true);
        out.put("receivedAt", Instant.now().toString());
        if (sampleOverrides != null) out.putAll(sampleOverrides);
        return out;
    }

    public Map<String, Object> postMessage(String botToken, Map<String, Object> params) {
        String channel = requireValidChannel(params.get("channel"));
        String text = requireValidText(params.get("text"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("channel", channel);
        payload.put("text", text);
        if (params.get("blocks") instanceof List<?> blocks && !blocks.isEmpty()) {
            payload.put("blocks", blocks);
        }
        String threadTs = stringVal(params.get("threadTs"));
        if (threadTs != null && !threadTs.isBlank()) {
            payload.put("thread_ts", requireValidTs(threadTs, "threadTs"));
        }
        if (Boolean.TRUE.equals(params.get("replyBroadcast"))) {
            payload.put("reply_broadcast", true);
        }
        Map<String, Object> resp = postSlackJson(SLACK_API_BASE + "/chat.postMessage", payload, botToken, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "SLACK");
        out.put("operation", "SLACK_POST_MESSAGE");
        out.put("channel", Objects.toString(resp.get("channel"), channel));
        out.put("ts", resp.get("ts"));
        out.put("threadTs", payload.get("thread_ts"));
        out.put("sentAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> replyMessage(String botToken, Map<String, Object> params) {
        String channel = requireValidChannel(params.get("channel"));
        String threadTs = requireValidTs(stringVal(params.get("threadTs")), "threadTs");
        String text = requireValidText(params.get("text"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("channel", channel);
        payload.put("thread_ts", threadTs);
        payload.put("text", text);
        if (params.get("blocks") instanceof List<?> blocks && !blocks.isEmpty()) {
            payload.put("blocks", blocks);
        }
        if (Boolean.TRUE.equals(params.get("replyBroadcast"))) {
            payload.put("reply_broadcast", true);
        }
        Map<String, Object> resp = postSlackJson(SLACK_API_BASE + "/chat.postMessage", payload, botToken, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "SLACK");
        out.put("operation", "SLACK_REPLY_MESSAGE");
        out.put("channel", Objects.toString(resp.get("channel"), channel));
        out.put("ts", resp.get("ts"));
        out.put("threadTs", threadTs);
        out.put("sentAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> updateMessage(String botToken, Map<String, Object> params) {
        String channel = requireValidChannel(params.get("channel"));
        String ts = requireValidTs(stringVal(params.get("ts")), "ts");
        String text = requireValidText(params.get("text"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("channel", channel);
        payload.put("ts", ts);
        payload.put("text", text);
        if (params.get("blocks") instanceof List<?> blocks && !blocks.isEmpty()) {
            payload.put("blocks", blocks);
        }
        Map<String, Object> resp = postSlackJson(SLACK_API_BASE + "/chat.update", payload, botToken, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "SLACK");
        out.put("operation", "SLACK_UPDATE_MESSAGE");
        out.put("channel", Objects.toString(resp.get("channel"), channel));
        out.put("ts", Objects.toString(resp.get("ts"), ts));
        out.put("updatedAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> addReaction(String botToken, Map<String, Object> params) {
        String channel = requireValidChannel(params.get("channel"));
        String ts = requireValidTs(stringVal(params.get("ts")), "ts");
        String rawEmoji = stringVal(params.get("emoji"));
        if (rawEmoji == null || rawEmoji.isBlank()) {
            rawEmoji = stringVal(params.get("name"));
        }
        String emoji = normalizeAndValidateEmoji(rawEmoji);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("channel", channel);
        payload.put("timestamp", ts);
        payload.put("name", emoji);
        Map<String, Object> resp = postSlackJson(SLACK_API_BASE + "/reactions.add", payload, botToken, true);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "SLACK");
        out.put("operation", "SLACK_ADD_REACTION");
        out.put("channel", channel);
        out.put("ts", ts);
        out.put("emoji", emoji);
        out.put("alreadyReacted", Boolean.TRUE.equals(resp.get("_alreadyReacted")));
        out.put("reactedAt", Instant.now().toString());
        return out;
    }

    private Map<String, Object> postSlackJson(String url, Map<String, Object> body, String botToken, boolean allowAlreadyReacted) {
        if (botToken == null || botToken.isBlank()) {
            throw new ConnectorUnauthorizedException("Slack bot/access token is missing");
        }
        try {
            String json = JSON_MAPPER.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + botToken)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new ConnectorUnauthorizedException("Slack API returned HTTP " + status);
            }
            if (status == 429) {
                String retryAfter = response.headers().firstValue("Retry-After").orElse("unknown");
                throw new RuntimeException("Slack API rate limited (429), Retry-After=" + retryAfter);
            }
            if (status < 200 || status >= 300) {
                throw new RuntimeException("Slack API transient error HTTP " + status);
            }
            Map<String, Object> parsed = JSON_MAPPER.readValue(response.body(), MAP_TYPE);
            if (!Boolean.TRUE.equals(parsed.get("ok"))) {
                String err = Objects.toString(parsed.get("error"), "unknown_error");
                if (allowAlreadyReacted && "already_reacted".equals(err)) {
                    Map<String, Object> idem = new LinkedHashMap<>(parsed);
                    idem.put("_alreadyReacted", true);
                    return idem;
                }
                classifySlackError(err);
            }
            return parsed;
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Slack API request failed: " + e.getMessage(), e);
        }
    }

    private static void classifySlackError(String error) {
        switch (error) {
            case "invalid_auth", "token_revoked", "account_inactive", "not_authed", "missing_scope", "token_expired" ->
                    throw new ConnectorUnauthorizedException("Slack API auth/scope error: " + error);
            case "channel_not_found", "message_not_found", "thread_not_found", "not_in_channel" ->
                    throw new ConnectorNotFoundException("Slack resource error: " + error);
            case "ratelimited" ->
                    throw new RuntimeException("Slack API rate limited (ratelimited)");
            case "internal_error", "service_unavailable", "fatal_error" ->
                    throw new RuntimeException("Slack API transient error: " + error);
            default ->
                    throw new ConnectorValidationException("Slack API rejected request: " + error);
        }
    }

    private static String requireValidChannel(Object raw) {
        String ch = stringVal(raw);
        if (ch == null || ch.isBlank()) {
            throw new ConnectorValidationException("channel is required");
        }
        String trimmed = ch.trim();
        if (!CHANNEL_PATTERN.matcher(trimmed).matches()) {
            throw new ConnectorValidationException("Invalid Slack channel ID format: " + trimmed);
        }
        return trimmed;
    }

    private static String requireValidTs(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new ConnectorValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (!TS_PATTERN.matcher(trimmed).matches()) {
            throw new ConnectorValidationException("Invalid Slack timestamp in '" + field + "'");
        }
        return trimmed;
    }

    private static String requireValidText(Object raw) {
        String text = stringVal(raw);
        if (text == null || text.isBlank()) {
            throw new ConnectorValidationException("text is required");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw new ConnectorValidationException("text must not exceed " + MAX_TEXT_LENGTH + " characters");
        }
        return text;
    }

    private static String normalizeAndValidateEmoji(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ConnectorValidationException("emoji is required");
        }
        String cleaned = raw.trim();
        if (cleaned.startsWith(":") && cleaned.endsWith(":") && cleaned.length() > 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        cleaned = cleaned.toLowerCase(Locale.ROOT);
        if (!EMOJI_PATTERN.matcher(cleaned).matches()) {
            throw new ConnectorValidationException("Invalid Slack emoji name: " + raw);
        }
        return cleaned;
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static Map<String, Object> parseJsonBytes(byte[] rawBody) {
        try {
            return JSON_MAPPER.readValue(rawBody, MAP_TYPE);
        } catch (Exception e) {
            throw new ConnectorValidationException("Invalid Slack JSON payload");
        }
    }

    private static Map<String, Object> parseJson(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JSON_MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String writeJson(Map<String, Object> map) {
        try {
            return JSON_MAPPER.writeValueAsString(map);
        } catch (Exception e) {
            return "{}";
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

    private static String stringVal(Object v) {
        return v != null ? String.valueOf(v) : null;
    }
}
