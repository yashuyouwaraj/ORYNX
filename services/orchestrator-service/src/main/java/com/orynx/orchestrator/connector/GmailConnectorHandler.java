package com.orynx.orchestrator.connector;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Component
public class GmailConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_MESSAGE_RECEIVED = "gmail.message.received";
    private static final String GMAIL_API_BASE = "https://gmail.googleapis.com/gmail/v1/users/me";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public GmailConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.GMAIL;
    }

    @Override
    public String displayName() {
        return "Gmail";
    }

    @Override
    public DeliveryMode deliveryMode() {
        return DeliveryMode.POLLING;
    }

    @Override
    public List<ConnectorAuthType> supportedAuthTypes() {
        return List.of(ConnectorAuthType.OAUTH2);
    }

    @Override
    public List<String> supportedEvents() {
        return List.of(EVENT_MESSAGE_RECEIVED);
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (!EVENT_MESSAGE_RECEIVED.equals(eventType)) {
            throw new ConnectorValidationException("Unsupported Gmail event type: " + eventType);
        }
    }

    @Override
    public PollResult pollNewEvents(
            ConnectorSubscription subscription,
            ConnectorConnection connection,
            String accessToken
    ) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        Map<String, Object> cursor = parseJson(subscription.getPollCursorJson());

        String query = buildGmailQuery(config);
        StringBuilder url = new StringBuilder(GMAIL_API_BASE + "/messages?maxResults=20");
        if (!query.isBlank()) {
            url.append("&q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        }
        String label = stringVal(config.get("label"));
        if (label != null && !label.isBlank()) {
            url.append("&labelIds=").append(URLEncoder.encode(label.trim(), StandardCharsets.UTF_8));
        }

        Map<String, Object> listResp = getJson(url.toString(), accessToken);
        List<?> messages = listResp.get("messages") instanceof List<?> m ? m : List.of();

        @SuppressWarnings("unchecked")
        Set<String> seenIds = cursor.get("seenMessageIds") instanceof List<?> ids
                ? new LinkedHashSet<>(ids.stream().map(String::valueOf).toList())
                : new LinkedHashSet<>();

        List<NormalizedEvent> newEvents = new ArrayList<>();
        for (Object item : messages) {
            if (!(item instanceof Map<?, ?> msgRef)) continue;
            String msgId = stringVal(msgRef.get("id"));
            if (msgId == null || seenIds.contains(msgId)) continue;

            Map<String, Object> fullMsg = getJson(GMAIL_API_BASE + "/messages/" + msgId + "?format=metadata", accessToken);
            Map<String, Object> normalized = normalizeEmail(fullMsg, config);
            if (normalized != null) {
                newEvents.add(new NormalizedEvent(msgId, EVENT_MESSAGE_RECEIVED, normalized));
            }
            seenIds.add(msgId);
        }

        // Bound cursor history to last 200 message IDs
        List<String> bounded = seenIds.stream().skip(Math.max(0, seenIds.size() - 200)).toList();
        Map<String, Object> nextCursor = new LinkedHashMap<>();
        nextCursor.put("seenMessageIds", bounded);
        nextCursor.put("lastPolledAt", Instant.now().toString());
        return new PollResult(newEvents, writeJson(nextCursor));
    }

    static String buildGmailQuery(Map<String, Object> config) {
        List<String> parts = new ArrayList<>();
        String sender = stringVal(config.get("sender"));
        if (sender != null && !sender.isBlank()) parts.add("from:" + sender.trim());
        String subject = stringVal(config.get("subject"));
        if (subject != null && !subject.isBlank()) parts.add("subject:\"" + subject.trim() + "\"");
        String query = stringVal(config.get("query"));
        if (query != null && !query.isBlank()) parts.add(query.trim());
        return String.join(" ", parts);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> normalizeEmail(Map<String, Object> msg, Map<String, Object> config) {
        String id = stringVal(msg.get("id"));
        String threadId = stringVal(msg.get("threadId"));
        String snippet = stringVal(msg.get("snippet"));
        List<?> labelIds = msg.get("labelIds") instanceof List<?> l ? l : List.of();

        String from = "";
        String to = "";
        String subject = "";
        String date = "";
        if (msg.get("payload") instanceof Map<?, ?> payload && payload.get("headers") instanceof List<?> headers) {
            for (Object hObj : headers) {
                if (!(hObj instanceof Map<?, ?> h)) continue;
                String name = stringVal(h.get("name"));
                String value = stringVal(h.get("value"));
                if (name == null || value == null) continue;
                switch (name.toLowerCase(Locale.ROOT)) {
                    case "from" -> from = value;
                    case "to" -> to = value;
                    case "subject" -> subject = value;
                    case "date" -> date = value;
                }
            }
        }

        String senderFilter = stringVal(config.get("sender"));
        if (senderFilter != null && !senderFilter.isBlank()
                && !from.toLowerCase(Locale.ROOT).contains(senderFilter.trim().toLowerCase(Locale.ROOT))) {
            return null;
        }
        String subjectFilter = stringVal(config.get("subject"));
        if (subjectFilter != null && !subjectFilter.isBlank()
                && !subject.toLowerCase(Locale.ROOT).contains(subjectFilter.trim().toLowerCase(Locale.ROOT))) {
            return null;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GMAIL");
        out.put("eventType", EVENT_MESSAGE_RECEIVED);
        out.put("messageId", id);
        out.put("threadId", threadId);
        out.put("from", from);
        out.put("to", to);
        out.put("subject", subject);
        out.put("date", date);
        out.put("snippet", snippet);
        out.put("labelIds", labelIds);
        out.put("receivedAt", Instant.now().toString());
        return out;
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GMAIL");
        out.put("eventType", EVENT_MESSAGE_RECEIVED);
        out.put("messageId", "test-msg-" + UUID.randomUUID().toString().substring(0, 8));
        out.put("threadId", "test-thread-1");
        out.put("from", Objects.toString(config.get("sender"), "alerts@example.com"));
        out.put("to", "me@example.com");
        out.put("subject", Objects.toString(config.get("subject"), "Sample Matching Email"));
        out.put("snippet", "This is a dry-run Gmail test event payload.");
        out.put("labelIds", config.get("label") != null ? List.of(config.get("label")) : List.of("INBOX"));
        out.put("testEvent", true);
        out.put("receivedAt", Instant.now().toString());
        if (sampleOverrides != null) out.putAll(sampleOverrides);
        return out;
    }

    public Map<String, Object> listMessages(String accessToken, String query) {
        StringBuilder url = new StringBuilder(GMAIL_API_BASE + "/messages?maxResults=20");
        if (query != null && !query.isBlank()) {
            url.append("&q=").append(URLEncoder.encode(query.trim(), StandardCharsets.UTF_8));
        }
        Map<String, Object> list = getJson(url.toString(), accessToken);
        List<?> messages = list.get("messages") instanceof List<?> m ? m : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messages", messages);
        out.put("resultSizeEstimate", list.get("resultSizeEstimate"));
        return out;
    }

    private Map<String, Object> getJson(String url, String accessToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() == 401) {
                throw new ConnectorUnauthorizedException("Gmail API returned 401 Unauthorized");
            }
            if (response.statusCode() == 429) {
                throw new RuntimeException("Gmail API rate limit exceeded (429)");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Gmail API HTTP " + response.statusCode());
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Gmail API request failed: " + e.getMessage(), e);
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

    private static String stringVal(Object v) {
        return v != null ? String.valueOf(v) : null;
    }
}
