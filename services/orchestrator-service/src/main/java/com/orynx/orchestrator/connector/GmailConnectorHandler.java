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

    public Map<String, Object> sendMessage(String accessToken, Map<String, Object> params) {
        List<String> to = parseAndValidateEmails(params.get("to"), "to", true);
        List<String> cc = parseAndValidateEmails(params.get("cc"), "cc", false);
        List<String> bcc = parseAndValidateEmails(params.get("bcc"), "bcc", false);
        String subject = sanitizeHeaderValue(stringVal(params.get("subject")), "subject", true);
        String bodyText = stringVal(params.get("bodyText"));
        if (bodyText == null || bodyText.isBlank()) {
            bodyText = stringVal(params.get("body"));
        }
        String bodyHtml = stringVal(params.get("bodyHtml"));
        if ((bodyText == null || bodyText.isBlank()) && (bodyHtml == null || bodyHtml.isBlank())) {
            throw new ConnectorValidationException("Either bodyText (or body) or bodyHtml is required");
        }

        String mime = buildMimeMessage(to, cc, bcc, subject, bodyText, bodyHtml, null, null);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(mime.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> resp = postJson(GMAIL_API_BASE + "/messages/send", Map.of("raw", raw), accessToken);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GMAIL");
        out.put("operation", "GMAIL_SEND_MESSAGE");
        out.put("messageId", resp.get("id"));
        out.put("threadId", resp.get("threadId"));
        out.put("labelIds", resp.get("labelIds") instanceof List<?> l ? l : List.of());
        out.put("to", to);
        if (!cc.isEmpty()) out.put("cc", cc);
        if (!bcc.isEmpty()) out.put("bcc", bcc);
        out.put("subject", subject);
        out.put("sentAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> replyToMessage(String accessToken, Map<String, Object> params) {
        String originalMessageId = stringVal(params.get("messageId"));
        if (originalMessageId == null || originalMessageId.isBlank()) {
            throw new ConnectorValidationException("messageId is required for GMAIL_REPLY_MESSAGE");
        }
        String trimmedId = originalMessageId.trim();
        if (!trimmedId.matches("^[A-Za-z0-9_-]{3,128}$")) {
            throw new ConnectorValidationException("Invalid Gmail messageId format");
        }

        String bodyText = stringVal(params.get("bodyText"));
        if (bodyText == null || bodyText.isBlank()) {
            bodyText = stringVal(params.get("body"));
        }
        String bodyHtml = stringVal(params.get("bodyHtml"));
        if ((bodyText == null || bodyText.isBlank()) && (bodyHtml == null || bodyHtml.isBlank())) {
            throw new ConnectorValidationException("Either bodyText (or body) or bodyHtml is required");
        }

        String metaUrl = GMAIL_API_BASE + "/messages/" + URLEncoder.encode(trimmedId, StandardCharsets.UTF_8)
                + "?format=metadata&metadataHeaders=Subject&metadataHeaders=From&metadataHeaders=Reply-To"
                + "&metadataHeaders=Message-ID&metadataHeaders=References";
        Map<String, Object> original = getJson(metaUrl, accessToken);
        String threadId = stringVal(original.get("threadId"));
        if (threadId == null || threadId.isBlank()) {
            throw new ConnectorValidationException(
                    "Original message '" + trimmedId + "' has no threadId; refusing to start a new conversation");
        }

        Map<String, String> origHeaders = extractHeaders(original);
        List<String> to = params.get("to") != null && !String.valueOf(params.get("to")).isBlank()
                ? parseAndValidateEmails(params.get("to"), "to", true)
                : parseAndValidateEmails(
                        extractEmailAddress(origHeaders.getOrDefault("reply-to", origHeaders.get("from"))),
                        "to",
                        true
                );
        List<String> cc = parseAndValidateEmails(params.get("cc"), "cc", false);
        List<String> bcc = parseAndValidateEmails(params.get("bcc"), "bcc", false);

        String baseSubject = stringVal(params.get("subject"));
        if (baseSubject == null || baseSubject.isBlank()) {
            String origSubj = origHeaders.getOrDefault("subject", "");
            baseSubject = origSubj.toLowerCase(Locale.ROOT).startsWith("re:") ? origSubj : "Re: " + origSubj;
        }
        String subject = sanitizeHeaderValue(baseSubject, "subject", true);

        String rfcMessageId = sanitizeOptionalHeader(origHeaders.get("message-id"));
        String origReferences = sanitizeOptionalHeader(origHeaders.get("references"));
        String references = (origReferences != null && rfcMessageId != null)
                ? origReferences + " " + rfcMessageId
                : (rfcMessageId != null ? rfcMessageId : origReferences);

        String mime = buildMimeMessage(to, cc, bcc, subject, bodyText, bodyHtml, rfcMessageId, references);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(mime.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("raw", raw);
        payload.put("threadId", threadId);

        Map<String, Object> resp = postJson(GMAIL_API_BASE + "/messages/send", payload, accessToken);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GMAIL");
        out.put("operation", "GMAIL_REPLY_MESSAGE");
        out.put("messageId", resp.get("id"));
        out.put("inReplyToMessageId", trimmedId);
        out.put("threadId", resp.get("threadId") != null ? resp.get("threadId") : threadId);
        out.put("labelIds", resp.get("labelIds") instanceof List<?> l ? l : List.of());
        out.put("to", to);
        if (!cc.isEmpty()) out.put("cc", cc);
        if (!bcc.isEmpty()) out.put("bcc", bcc);
        out.put("subject", subject);
        out.put("sentAt", Instant.now().toString());
        return out;
    }

    private static Map<String, String> extractHeaders(Map<String, Object> msg) {
        Map<String, String> out = new LinkedHashMap<>();
        if (msg != null && msg.get("payload") instanceof Map<?, ?> payload
                && payload.get("headers") instanceof List<?> headers) {
            for (Object hObj : headers) {
                if (!(hObj instanceof Map<?, ?> h)) continue;
                String name = stringVal(h.get("name"));
                String value = stringVal(h.get("value"));
                if (name != null && value != null) {
                    out.put(name.toLowerCase(Locale.ROOT), value);
                }
            }
        }
        return out;
    }

    private static String extractEmailAddress(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return null;
        }
        int lt = headerValue.indexOf('<');
        int gt = headerValue.indexOf('>', lt + 1);
        if (lt >= 0 && gt > lt) {
            return headerValue.substring(lt + 1, gt).trim();
        }
        return headerValue.trim();
    }

    private static List<String> parseAndValidateEmails(Object raw, String field, boolean required) {
        List<String> result = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) {
                    result.add(part.trim());
                }
            }
        }
        if (required && result.isEmpty()) {
            throw new ConnectorValidationException("At least one valid recipient is required in '" + field + "'");
        }
        for (String addr : result) {
            if (addr.contains("\r") || addr.contains("\n") || !addr.matches("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]+$")) {
                throw new ConnectorValidationException("Invalid email address in '" + field + "': " + addr);
            }
        }
        return result;
    }

    private static String sanitizeHeaderValue(String raw, String field, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new ConnectorValidationException(field + " is required");
            }
            return "";
        }
        if (raw.contains("\r") || raw.contains("\n")) {
            throw new ConnectorValidationException(field + " must not contain CR/LF characters");
        }
        return raw.trim();
    }

    private static String sanitizeOptionalHeader(String raw) {
        if (raw == null || raw.isBlank() || raw.contains("\r") || raw.contains("\n")) {
            return null;
        }
        return raw.trim();
    }

    private static String buildMimeMessage(
            List<String> to,
            List<String> cc,
            List<String> bcc,
            String subject,
            String bodyText,
            String bodyHtml,
            String inReplyTo,
            String references
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("To: ").append(String.join(", ", to)).append("\r\n");
        if (!cc.isEmpty()) sb.append("Cc: ").append(String.join(", ", cc)).append("\r\n");
        if (!bcc.isEmpty()) sb.append("Bcc: ").append(String.join(", ", bcc)).append("\r\n");
        sb.append("Subject: ").append(subject).append("\r\n");
        if (inReplyTo != null) sb.append("In-Reply-To: ").append(inReplyTo).append("\r\n");
        if (references != null) sb.append("References: ").append(references).append("\r\n");
        sb.append("MIME-Version: 1.0\r\n");

        boolean hasText = bodyText != null && !bodyText.isBlank();
        boolean hasHtml = bodyHtml != null && !bodyHtml.isBlank();
        if (hasText && hasHtml) {
            String boundary = "orynx-" + UUID.randomUUID().toString().replace("-", "");
            sb.append("Content-Type: multipart/alternative; boundary=\"").append(boundary).append("\"\r\n\r\n");
            sb.append("--").append(boundary).append("\r\n");
            sb.append("Content-Type: text/plain; charset=\"UTF-8\"\r\n\r\n");
            sb.append(bodyText).append("\r\n\r\n");
            sb.append("--").append(boundary).append("\r\n");
            sb.append("Content-Type: text/html; charset=\"UTF-8\"\r\n\r\n");
            sb.append(bodyHtml).append("\r\n\r\n");
            sb.append("--").append(boundary).append("--\r\n");
        } else if (hasHtml) {
            sb.append("Content-Type: text/html; charset=\"UTF-8\"\r\n\r\n");
            sb.append(bodyHtml).append("\r\n");
        } else {
            sb.append("Content-Type: text/plain; charset=\"UTF-8\"\r\n\r\n");
            sb.append(bodyText).append("\r\n");
        }
        return sb.toString();
    }

    private Map<String, Object> postJson(String url, Map<String, Object> body, String accessToken) {
        try {
            String json = JSON_MAPPER.writeValueAsString(body);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            return handleGmailResponse(response);
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Gmail API send request failed: " + e.getMessage(), e);
        }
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
            return handleGmailResponse(response);
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Gmail API request failed: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> handleGmailResponse(HttpResponse<String> response) throws Exception {
        int status = response.statusCode();
        if (status == 401) {
            throw new ConnectorUnauthorizedException("Gmail API returned 401 Unauthorized");
        }
        if (status == 403) {
            throw new ConnectorUnauthorizedException("Gmail API returned 403 Forbidden (insufficient OAuth scope or permission)");
        }
        if (status == 404) {
            throw new ConnectorNotFoundException("Gmail resource not found (404)");
        }
        if (status == 400) {
            throw new ConnectorValidationException("Gmail API rejected request (400)");
        }
        if (status == 429) {
            throw new RuntimeException("Gmail API rate limit exceeded (429)");
        }
        if (status < 200 || status >= 300) {
            throw new RuntimeException("Gmail API transient error HTTP " + status);
        }
        return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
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
