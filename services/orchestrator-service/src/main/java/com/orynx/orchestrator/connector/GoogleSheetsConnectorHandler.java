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
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Component
public class GoogleSheetsConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_ROW_CREATED = "sheets.row.created";
    public static final String EVENT_ROW_UPDATED = "sheets.row.updated";
    private static final String SHEETS_API_BASE = "https://sheets.googleapis.com/v4/spreadsheets";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public GoogleSheetsConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.GOOGLE_SHEETS;
    }

    @Override
    public String displayName() {
        return "Google Sheets";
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
        return List.of(EVENT_ROW_CREATED, EVENT_ROW_UPDATED);
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (!EVENT_ROW_CREATED.equals(eventType) && !EVENT_ROW_UPDATED.equals(eventType)) {
            throw new ConnectorValidationException("Unsupported Google Sheets event type: " + eventType);
        }
        String spreadsheetId = config != null ? stringVal(config.get("spreadsheetId")) : null;
        if (spreadsheetId == null || spreadsheetId.isBlank()) {
            throw new ConnectorValidationException("spreadsheetId is required for Google Sheets subscriptions");
        }
        String worksheetName = config != null ? stringVal(config.get("worksheetName")) : null;
        if (worksheetName == null || worksheetName.isBlank()) {
            throw new ConnectorValidationException("worksheetName is required for Google Sheets subscriptions");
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

        String spreadsheetId = stringVal(config.get("spreadsheetId")).trim();
        String worksheetName = stringVal(config.get("worksheetName")).trim();
        String keyColumn = stringVal(config.get("keyColumn"));
        String filterColumn = stringVal(config.get("filterColumn"));
        String filterValue = stringVal(config.get("filterValue"));

        String encodedRange = URLEncoder.encode(worksheetName + "!A1:ZZ", StandardCharsets.UTF_8);
        String url = SHEETS_API_BASE + "/" + URLEncoder.encode(spreadsheetId, StandardCharsets.UTF_8)
                + "/values/" + encodedRange;

        Map<String, Object> resp = getJson(url, accessToken);
        List<List<Object>> rows = resp.get("values") instanceof List<?> v ? (List<List<Object>>) v : List.of();
        if (rows.isEmpty()) {
            return new PollResult(List.of(), writeJson(cursor));
        }

        List<String> headers = rows.get(0).stream().map(Objects::toString).toList();
        int keyColIdx = (keyColumn != null && !keyColumn.isBlank()) ? headers.indexOf(keyColumn.trim()) : -1;
        int filterColIdx = (filterColumn != null && !filterColumn.isBlank()) ? headers.indexOf(filterColumn.trim()) : -1;

        Map<String, String> previousHashes = cursor.get("rowHashes") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, String>) m)
                : new LinkedHashMap<>();
        boolean initialized = Boolean.TRUE.equals(cursor.get("initialized"));

        Map<String, String> currentHashes = new LinkedHashMap<>();
        List<NormalizedEvent> events = new ArrayList<>();

        for (int i = 1; i < rows.size(); i++) {
            int rowNumber = i + 1;
            List<Object> row = rows.get(i);
            String rowKey = (keyColIdx >= 0 && keyColIdx < row.size() && !String.valueOf(row.get(keyColIdx)).isBlank())
                    ? String.valueOf(row.get(keyColIdx))
                    : "row-" + rowNumber;
            String rowHash = hashRow(row);
            currentHashes.put(rowKey, rowHash);

            if (!initialized) {
                continue;
            }

            if (filterColIdx >= 0) {
                String actualVal = filterColIdx < row.size() ? String.valueOf(row.get(filterColIdx)) : "";
                if (filterValue != null && !filterValue.equals(actualVal)) {
                    continue;
                }
            }

            String prevHash = previousHashes.get(rowKey);
            boolean isNew = prevHash == null;
            boolean isUpdated = prevHash != null && !prevHash.equals(rowHash);

            if (EVENT_ROW_CREATED.equals(subscription.getEventType()) && isNew) {
                String extId = spreadsheetId + ":" + worksheetName + ":" + rowKey + ":" + rowHash;
                events.add(new NormalizedEvent(extId, EVENT_ROW_CREATED,
                        buildRowPayload(EVENT_ROW_CREATED, spreadsheetId, worksheetName, rowNumber, rowKey, headers, row, null, rowHash)));
            } else if (EVENT_ROW_UPDATED.equals(subscription.getEventType()) && isUpdated) {
                String extId = spreadsheetId + ":" + worksheetName + ":" + rowKey + ":" + rowHash;
                events.add(new NormalizedEvent(extId, EVENT_ROW_UPDATED,
                        buildRowPayload(EVENT_ROW_UPDATED, spreadsheetId, worksheetName, rowNumber, rowKey, headers, row, prevHash, rowHash)));
            }
        }

        Map<String, Object> nextCursor = new LinkedHashMap<>();
        nextCursor.put("initialized", true);
        nextCursor.put("rowHashes", currentHashes);
        nextCursor.put("lastPolledAt", Instant.now().toString());
        return new PollResult(events, writeJson(nextCursor));
    }

    static Map<String, Object> buildRowPayload(
            String eventType,
            String spreadsheetId,
            String worksheetName,
            int rowNumber,
            String rowKey,
            List<String> headers,
            List<Object> row,
            String previousHash,
            String currentHash
    ) {
        Map<String, Object> namedValues = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            namedValues.put(headers.get(i), i < row.size() ? row.get(i) : "");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "GOOGLE_SHEETS");
        out.put("eventType", eventType);
        out.put("spreadsheetId", spreadsheetId);
        out.put("worksheetName", worksheetName);
        out.put("rowNumber", rowNumber);
        out.put("rowKey", rowKey);
        out.put("headers", headers);
        out.put("values", namedValues);
        out.put("previousHash", previousHash);
        out.put("currentHash", currentHash);
        out.put("receivedAt", Instant.now().toString());
        return out;
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> config = parseJson(subscription.getConfigJson());
        Map<String, Object> out = buildRowPayload(
                subscription.getEventType(),
                Objects.toString(config.get("spreadsheetId"), "sample-spreadsheet-id"),
                Objects.toString(config.get("worksheetName"), "Sheet1"),
                2,
                "row-2",
                List.of("id", "status", "owner"),
                List.of("101", "active", "ops@orynx.dev"),
                EVENT_ROW_UPDATED.equals(subscription.getEventType()) ? "prev-hash" : null,
                "curr-hash-" + UUID.randomUUID().toString().substring(0, 8)
        );
        out.put("testEvent", true);
        if (sampleOverrides != null) out.putAll(sampleOverrides);
        return out;
    }

    private static String hashRow(List<Object> row) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(JSON_MAPPER.writeValueAsString(row).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return String.valueOf(row.hashCode());
        }
    }

    public Map<String, Object> createSpreadsheet(String title, String accessToken) {
        try {
            Map<String, Object> properties = Map.of("title", title);
            Map<String, Object> sheet = Map.of("properties", Map.of("title", "AcceptanceTest"));
            Map<String, Object> body = Map.of("properties", properties, "sheets", List.of(sheet));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(SHEETS_API_BASE))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON_MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                String providerBody = response.body() != null
                        ? response.body().replaceAll("[\\r\\n]+", " ").substring(0, Math.min(response.body().length(), 300))
                        : "no response body";
                throw new ConnectorUnauthorizedException("Google Sheets create failed (HTTP " + response.statusCode() + "): " + providerBody);
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Sheets create failed: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> updateValues(String spreadsheetId, String range, List<List<Object>> values, String accessToken) {
        try {
            Map<String, Object> body = Map.of("range", range, "majorDimension", "ROWS", "values", values);
            String url = SHEETS_API_BASE + "/" + URLEncoder.encode(spreadsheetId, StandardCharsets.UTF_8)
                    + "/values/" + URLEncoder.encode(range, StandardCharsets.UTF_8)
                    + "?valueInputOption=USER_ENTERED";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(JSON_MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpExecutor.send(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ConnectorUnauthorizedException("Google Sheets update failed (HTTP " + response.statusCode() + ")");
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Sheets update failed: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> readValues(String spreadsheetId, String range, String accessToken) {
        String url = SHEETS_API_BASE + "/" + URLEncoder.encode(spreadsheetId, StandardCharsets.UTF_8)
                + "/values/" + URLEncoder.encode(range, StandardCharsets.UTF_8);
        return getJson(url, accessToken);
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
                throw new ConnectorUnauthorizedException("Google Sheets API returned 401 Unauthorized");
            }
            if (response.statusCode() == 429) {
                throw new RuntimeException("Google Sheets API rate limit exceeded (429)");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Google Sheets API HTTP " + response.statusCode());
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Google Sheets API request failed: " + e.getMessage(), e);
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
