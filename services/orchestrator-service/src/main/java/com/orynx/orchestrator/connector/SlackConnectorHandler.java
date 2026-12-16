package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Slack Events API & Slash Command connector handler.
 * Selected over Telegram for enterprise workspace alignment, standard HMAC-SHA256
 * X-Slack-Signature verification with replay window protection, and URL verification support.
 */
@Component
public class SlackConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_MESSAGE_RECEIVED = "slack.message.received";
    public static final String EVENT_COMMAND_RECEIVED = "slack.command.received";
    private static final long REPLAY_WINDOW_SECONDS = 300L;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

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
