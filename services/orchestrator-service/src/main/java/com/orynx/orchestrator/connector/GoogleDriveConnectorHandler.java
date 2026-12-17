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
public class GoogleDriveConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_FILE_CREATED = "drive.file.created";
    public static final String EVENT_FILE_CHANGED = "drive.file.changed";
    private static final String DRIVE_API_BASE = "https://www.googleapis.com/drive/v3/files";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public GoogleDriveConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.GOOGLE_DRIVE;
    }

    @Override
    public String displayName() {
        return "Google Drive";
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
        return List.of(EVENT_FILE_CREATED, EVENT_FILE_CHANGED);
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (!EVENT_FILE_CREATED.equals(eventType) && !EVENT_FILE_CHANGED.equals(eventType)) {
            throw new ConnectorValidationException("Unsupported Google Drive event type: " + eventType);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public PollResult pollNewEvents(
            ConnectorSubscription subscription,
            ConnectorConnection connection,
            String accessToken
    ) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        Map<String, Object> cursor = parseJson(subscription.getPollCursorJson());

        String folderId = stringVal(config.get("folderId"));
        String mimeTypesRaw = stringVal(config.get("mimeTypes"));
        List<String> allowedMimeTypes = (mimeTypesRaw != null && !mimeTypesRaw.isBlank())
                ? Arrays.stream(mimeTypesRaw.split(",")).map(String::trim).filter(s -> !s.isBlank()).toList()
                : List.of();

        StringBuilder q = new StringBuilder("trashed = false");
        if (folderId != null && !folderId.isBlank()) {
            q.append(" and '").append(folderId.trim()).append("' in parents");
        }
        String url = DRIVE_API_BASE
                + "?q=" + URLEncoder.encode(q.toString(), StandardCharsets.UTF_8)
                + "&fields=" + URLEncoder.encode("files(id,name,mimeType,parents,size,webViewLink,createdTime,modifiedTime,version,owners)", StandardCharsets.UTF_8)
                + "&orderBy=" + URLEncoder.encode("modifiedTime desc", StandardCharsets.UTF_8)
                + "&pageSize=50";

        Map<String, Object> resp = getJson(url, accessToken);
        List<Map<String, Object>> files = resp.get("files") instanceof List<?> f ? (List<Map<String, Object>>) f : List.of();

        Map<String, String> knownVersions = cursor.get("fileVersions") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, String>) m)
                : new LinkedHashMap<>();
        boolean initialized = Boolean.TRUE.equals(cursor.get("initialized"));

        Map<String, String> nextVersions = new LinkedHashMap<>(knownVersions);
        List<NormalizedEvent> events = new ArrayList<>();

        for (Map<String, Object> file : files) {
            String fileId = stringVal(file.get("id"));
            if (fileId == null) continue;
            String mimeType = stringVal(file.get("mimeType"));
            if (!allowedMimeTypes.isEmpty() && (mimeType == null || !allowedMimeTypes.contains(mimeType))) {
                continue;
            }
            String modifiedTime = Objects.toString(file.get("modifiedTime"), "");
            String version = Objects.toString(file.get("version"), "1");
            String versionStamp = modifiedTime + ":" + version;
            String prevStamp = knownVersions.get(fileId);
            nextVersions.put(fileId, versionStamp);

            if (!initialized) {
                continue;
            }

            if (EVENT_FILE_CREATED.equals(subscription.getEventType()) && prevStamp == null) {
                String extId = fileId + ":created:" + versionStamp;
                events.add(new NormalizedEvent(extId, EVENT_FILE_CREATED,
                        normalizeFile(EVENT_FILE_CREATED, file, folderId)));
            } else if (EVENT_FILE_CHANGED.equals(subscription.getEventType())
                    && prevStamp != null && !prevStamp.equals(versionStamp)) {
                String extId = fileId + ":changed:" + versionStamp;
                events.add(new NormalizedEvent(extId, EVENT_FILE_CHANGED,
                        normalizeFile(EVENT_FILE_CHANGED, file, folderId)));
            }
        }

        Map<String, Object> nextCursor = new LinkedHashMap<>();
        nextCursor.put("initialized", true);
        nextCursor.put("fileVersions", nextVersions);
        nextCursor.put("lastPolledAt", Instant.now().toString());
        return new PollResult(events, writeJson(nextCursor));
    }

    static Map<String, Object> normalizeFile(String eventType, Map<String, Object> file, String configuredFolderId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GOOGLE_DRIVE");
        out.put("eventType", eventType);
        out.put("fileId", file.get("id"));
        out.put("name", file.get("name"));
        out.put("mimeType", file.get("mimeType"));
        out.put("folderId", configuredFolderId);
        out.put("parents", file.get("parents"));
        out.put("sizeBytes", file.get("size"));
        out.put("webViewLink", file.get("webViewLink"));
        out.put("createdTime", file.get("createdTime"));
        out.put("modifiedTime", file.get("modifiedTime"));
        out.put("version", file.get("version"));
        out.put("owners", file.get("owners"));
        out.put("receivedAt", Instant.now().toString());
        return out;
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        String now = Instant.now().toString();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GOOGLE_DRIVE");
        out.put("eventType", subscription.getEventType());
        out.put("fileId", "test-file-" + UUID.randomUUID().toString().substring(0, 8));
        out.put("name", "Q4-Automation-Report.pdf");
        out.put("mimeType", "application/pdf");
        out.put("folderId", Objects.toString(config.get("folderId"), "root"));
        out.put("sizeBytes", "48120");
        out.put("webViewLink", "https://drive.google.com/file/d/sample/view");
        out.put("createdTime", now);
        out.put("modifiedTime", now);
        out.put("testEvent", true);
        out.put("receivedAt", now);
        if (sampleOverrides != null) out.putAll(sampleOverrides);
        return out;
    }

    public Map<String, Object> createTextFile(String name, String content, String accessToken) {
        try {
            String boundary = "orynx-" + UUID.randomUUID();
            String metadata = JSON_MAPPER.writeValueAsString(Map.of("name", name, "mimeType", "text/plain"));
            String multipart = "--" + boundary + "\r\n"
                    + "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                    + metadata + "\r\n--" + boundary + "\r\n"
                    + "Content-Type: text/plain\r\n\r\n"
                    + content + "\r\n--" + boundary + "--\r\n";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "multipart/related; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofString(multipart, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ConnectorUnauthorizedException("Google Drive create failed (HTTP " + response.statusCode() + ")");
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Drive create failed: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> getFileMetadata(String fileId, String accessToken) {
        String url = DRIVE_API_BASE + "/" + URLEncoder.encode(fileId, StandardCharsets.UTF_8)
                + "?fields=" + URLEncoder.encode("id,name,mimeType,size,webViewLink,createdTime,modifiedTime,version", StandardCharsets.UTF_8);
        return getJson(url, accessToken);
    }

    public Map<String, Object> getFileContent(String fileId, String accessToken) {
        try {
            String url = DRIVE_API_BASE + "/" + URLEncoder.encode(fileId, StandardCharsets.UTF_8) + "?alt=media";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ConnectorUnauthorizedException("Google Drive content read failed (HTTP " + response.statusCode() + ")");
            }
            return Map.of("fileId", fileId, "content", response.body());
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Drive content read failed: " + e.getMessage(), e);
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
            if (response.statusCode() == 401) {
                throw new ConnectorUnauthorizedException("Google Drive API returned 401 Unauthorized");
            }
            if (response.statusCode() == 429) {
                throw new RuntimeException("Google Drive API rate limit exceeded (429)");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Google Drive API HTTP " + response.statusCode());
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Drive API request failed: " + e.getMessage(), e);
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
