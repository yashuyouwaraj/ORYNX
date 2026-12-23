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
import java.util.regex.Pattern;

/**
 * Microsoft Graph connector handler for OneDrive and Excel actions.
 */
@Component
public class MicrosoftGraphConnectorHandler implements ConnectorProviderHandler {

    public static final String EVENT_FILE_CHANGED = "onedrive.file.changed";
    private static final String GRAPH_BASE = "https://graph.microsoft.com/v1.0";
    private static final Pattern ITEM_ID_PATTERN = Pattern.compile("^[A-Za-z0-9!._-]{3,128}$");
    private static final Pattern RANGE_PATTERN = Pattern.compile("^[A-Za-z]{1,3}\\d{1,7}(:[A-Za-z]{1,3}\\d{1,7})?$");
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public interface HttpExecutor {
        HttpResponse<String> send(HttpRequest request) throws Exception;
    }

    private HttpExecutor httpExecutor;

    public MicrosoftGraphConnectorHandler() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.httpExecutor = req -> client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void setHttpExecutor(HttpExecutor httpExecutor) {
        this.httpExecutor = httpExecutor;
    }

    @Override
    public ConnectorProviderType providerType() {
        return ConnectorProviderType.MICROSOFT_ONEDRIVE;
    }

    @Override
    public String displayName() {
        return "Microsoft Excel / OneDrive";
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
        return List.of(EVENT_FILE_CHANGED);
    }

    @Override
    public void validateEventAndConfig(String eventType, Map<String, Object> config) {
        if (!EVENT_FILE_CHANGED.equals(eventType)) {
            throw new ConnectorValidationException("Unsupported Microsoft event type: " + eventType);
        }
    }

    @Override
    public Map<String, Object> buildTestPayload(ConnectorSubscription subscription, Map<String, Object> sampleOverrides) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("eventType", EVENT_FILE_CHANGED);
        out.put("itemId", "test-item-" + UUID.randomUUID().toString().substring(0, 8));
        out.put("name", "sample.xlsx");
        out.put("testEvent", true);
        out.put("receivedAt", Instant.now().toString());
        if (sampleOverrides != null) out.putAll(sampleOverrides);
        return out;
    }

    // ---------- OneDrive Actions ----------

    public Map<String, Object> listFiles(String accessToken, Map<String, Object> params) {
        String folderId = stringVal(params.get("folderId"));
        String nextLink = stringVal(params.get("nextLink"));
        int top = params.get("top") instanceof Number n ? Math.min(200, Math.max(1, n.intValue())) : 50;
        String url;
        if (nextLink != null && nextLink.startsWith(GRAPH_BASE + "/")) {
            url = nextLink;
        } else if (folderId != null && !folderId.isBlank()) {
            url = GRAPH_BASE + "/me/drive/items/" + enc(requireValidItemId(folderId, "folderId")) + "/children?$top=" + top;
        } else {
            url = GRAPH_BASE + "/me/drive/root/children?$top=" + top;
        }
        Map<String, Object> resp = sendGraph("GET", url, null, "application/json", accessToken);
        return mapPagedList("ONEDRIVE_LIST_FILES", resp);
    }

    public Map<String, Object> getFile(String accessToken, Map<String, Object> params) {
        String itemId = requireValidItemId(params.get("itemId"), "itemId");
        Map<String, Object> resp = sendGraph("GET", GRAPH_BASE + "/me/drive/items/" + enc(itemId), null, "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "ONEDRIVE_GET_FILE");
        out.put("itemId", resp.get("id"));
        out.put("name", resp.get("name"));
        out.put("size", resp.get("size"));
        out.put("webUrl", resp.get("webUrl"));
        out.put("lastModifiedDateTime", resp.get("lastModifiedDateTime"));
        return out;
    }

    public Map<String, Object> uploadFile(String accessToken, Map<String, Object> params) {
        String fileName = requireSafeFileName(params.get("fileName"));
        String content = params.get("content") != null ? String.valueOf(params.get("content")) : "";
        String contentType = Objects.toString(params.get("contentType"), "text/plain; charset=utf-8");
        String folderId = stringVal(params.get("folderId"));
        String url = (folderId != null && !folderId.isBlank())
                ? GRAPH_BASE + "/me/drive/items/" + enc(requireValidItemId(folderId, "folderId")) + ":/" + enc(fileName) + ":/content"
                : GRAPH_BASE + "/me/drive/root:/" + enc(fileName) + ":/content";
        Map<String, Object> resp = sendGraphRaw("PUT", url, content.getBytes(StandardCharsets.UTF_8), contentType, accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "ONEDRIVE_UPLOAD_FILE");
        out.put("itemId", resp.get("id"));
        out.put("name", resp.get("name"));
        out.put("size", resp.get("size"));
        out.put("webUrl", resp.get("webUrl"));
        return out;
    }

    public Map<String, Object> createFolder(String accessToken, Map<String, Object> params) {
        String name = requireSafeFileName(params.get("name"));
        String parentId = stringVal(params.get("parentId"));
        String url = (parentId != null && !parentId.isBlank())
                ? GRAPH_BASE + "/me/drive/items/" + enc(requireValidItemId(parentId, "parentId")) + "/children"
                : GRAPH_BASE + "/me/drive/root/children";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("folder", Map.of());
        body.put("@microsoft.graph.conflictBehavior", "fail");
        Map<String, Object> resp = sendGraph("POST", url, body, "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "ONEDRIVE_CREATE_FOLDER");
        out.put("itemId", resp.get("id"));
        out.put("name", resp.get("name"));
        out.put("webUrl", resp.get("webUrl"));
        return out;
    }

    public Map<String, Object> searchFiles(String accessToken, Map<String, Object> params) {
        String query = stringVal(params.get("query"));
        if (query == null || query.isBlank()) {
            throw new ConnectorValidationException("query is required for ONEDRIVE_SEARCH_FILES");
        }
        String safeQ = query.trim().replace("'", "''");
        String url = GRAPH_BASE + "/me/drive/root/search(q='" + enc(safeQ) + "')";
        Map<String, Object> resp = sendGraph("GET", url, null, "application/json", accessToken);
        return mapPagedList("ONEDRIVE_SEARCH_FILES", resp);
    }

    // ---------- Excel Actions ----------

    public Map<String, Object> listWorksheets(String accessToken, Map<String, Object> params) {
        String itemId = requireValidItemId(params.get("itemId"), "itemId");
        String url = GRAPH_BASE + "/me/drive/items/" + enc(itemId) + "/workbook/worksheets";
        Map<String, Object> resp = sendGraph("GET", url, null, "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "EXCEL_LIST_WORKSHEETS");
        out.put("itemId", itemId);
        out.put("worksheets", resp.get("value") instanceof List<?> l ? l : List.of());
        return out;
    }

    public Map<String, Object> readRange(String accessToken, Map<String, Object> params) {
        String itemId = requireValidItemId(params.get("itemId"), "itemId");
        String worksheet = requireNonBlank(params.get("worksheet"), "worksheet");
        String range = requireValidRange(params.get("range"));
        String url = GRAPH_BASE + "/me/drive/items/" + enc(itemId)
                + "/workbook/worksheets('" + enc(worksheet) + "')/range(address='" + enc(range) + "')";
        Map<String, Object> resp = sendGraph("GET", url, null, "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "EXCEL_READ_RANGE");
        out.put("itemId", itemId);
        out.put("worksheet", worksheet);
        out.put("address", Objects.toString(resp.get("address"), range));
        out.put("values", resp.get("values") instanceof List<?> v ? v : List.of());
        return out;
    }

    public Map<String, Object> writeRange(String accessToken, Map<String, Object> params) {
        String itemId = requireValidItemId(params.get("itemId"), "itemId");
        String worksheet = requireNonBlank(params.get("worksheet"), "worksheet");
        String range = requireValidRange(params.get("range"));
        if (!(params.get("values") instanceof List<?> values) || values.isEmpty()) {
            throw new ConnectorValidationException("values must be a non-empty 2D array");
        }
        String url = GRAPH_BASE + "/me/drive/items/" + enc(itemId)
                + "/workbook/worksheets('" + enc(worksheet) + "')/range(address='" + enc(range) + "')";
        Map<String, Object> resp = sendGraph("PATCH", url, Map.of("values", values), "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "EXCEL_WRITE_RANGE");
        out.put("itemId", itemId);
        out.put("worksheet", worksheet);
        out.put("address", Objects.toString(resp.get("address"), range));
        out.put("updatedAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> appendRows(String accessToken, Map<String, Object> params) {
        String itemId = requireValidItemId(params.get("itemId"), "itemId");
        String worksheet = requireNonBlank(params.get("worksheet"), "worksheet");
        String table = requireNonBlank(params.get("table"), "table");
        if (!(params.get("values") instanceof List<?> values) || values.isEmpty()) {
            throw new ConnectorValidationException("values must be a non-empty 2D array");
        }
        String url = GRAPH_BASE + "/me/drive/items/" + enc(itemId)
                + "/workbook/worksheets('" + enc(worksheet) + "')/tables('" + enc(table) + "')/rows/add";
        Map<String, Object> resp = sendGraph("POST", url, Map.of("values", values), "application/json", accessToken);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", "EXCEL_APPEND_ROWS");
        out.put("itemId", itemId);
        out.put("worksheet", worksheet);
        out.put("table", table);
        out.put("index", resp.get("index"));
        out.put("appendedAt", Instant.now().toString());
        return out;
    }

    public Map<String, Object> createWorkbook(String accessToken, Map<String, Object> params) {
        String fileName = requireSafeFileName(params.get("fileName"));
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
            fileName = fileName + ".xlsx";
        }
        Map<String, Object> uploadParams = new LinkedHashMap<>();
        uploadParams.put("fileName", fileName);
        uploadParams.put("content", "");
        uploadParams.put("contentType", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        if (params.get("folderId") != null) uploadParams.put("folderId", params.get("folderId"));
        Map<String, Object> res = uploadFile(accessToken, uploadParams);
        res.put("operation", "EXCEL_CREATE_WORKBOOK");
        return res;
    }

    private Map<String, Object> mapPagedList(String op, Map<String, Object> resp) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", "MICROSOFT_ONEDRIVE");
        out.put("operation", op);
        out.put("items", resp.get("value") instanceof List<?> l ? l : List.of());
        if (resp.get("@odata.nextLink") != null) {
            out.put("nextLink", resp.get("@odata.nextLink"));
        }
        return out;
    }

    private Map<String, Object> sendGraph(String method, String url, Object body, String contentType, String accessToken) {
        try {
            byte[] bytes = body != null ? JSON_MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8) : null;
            return sendGraphRaw(method, url, bytes, contentType, accessToken);
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Microsoft Graph request failed: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> sendGraphRaw(String method, String url, byte[] body, String contentType, String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            throw new ConnectorUnauthorizedException("Microsoft Graph access token is missing");
        }
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken);
            if (body != null) {
                builder.header("Content-Type", contentType)
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> response = httpExecutor.send(builder.build());
            int status = response.statusCode();
            if (status == 401) {
                throw new ConnectorUnauthorizedException("Microsoft Graph returned 401 Unauthorized");
            }
            if (status == 403) {
                throw new ConnectorUnauthorizedException("Microsoft Graph returned 403 Forbidden (insufficient permissions)");
            }
            if (status == 404) {
                throw new ConnectorNotFoundException("Microsoft Graph resource not found (404)");
            }
            if (status == 400) {
                throw new ConnectorValidationException("Microsoft Graph rejected request (400)");
            }
            if (status == 429) {
                String retryAfter = response.headers().firstValue("Retry-After").orElse("unknown");
                throw new RuntimeException("Microsoft Graph rate limited (429), Retry-After=" + retryAfter);
            }
            if (status < 200 || status >= 300) {
                throw new RuntimeException("Microsoft Graph transient error HTTP " + status);
            }
            if (response.body() == null || response.body().isBlank()) {
                return Map.of();
            }
            return JSON_MAPPER.readValue(response.body(), MAP_TYPE);
        } catch (ConnectorUnauthorizedException | ConnectorValidationException | ConnectorNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Microsoft Graph request failed: " + e.getMessage(), e);
        }
    }

    private static String requireValidItemId(Object raw, String field) {
        String s = stringVal(raw);
        if (s == null || s.isBlank() || !ITEM_ID_PATTERN.matcher(s.trim()).matches()) {
            throw new ConnectorValidationException("Invalid OneDrive " + field);
        }
        return s.trim();
    }

    private static String requireSafeFileName(Object raw) {
        String s = stringVal(raw);
        if (s == null || s.isBlank() || s.contains("/") || s.contains("\\") || s.contains("..")) {
            throw new ConnectorValidationException("Invalid file/folder name");
        }
        return s.trim();
    }

    private static String requireValidRange(Object raw) {
        String s = stringVal(raw);
        if (s == null || s.isBlank() || !RANGE_PATTERN.matcher(s.trim()).matches()) {
            throw new ConnectorValidationException("Invalid Excel range format (expected e.g. A1:D10)");
        }
        return s.trim();
    }

    private static String requireNonBlank(Object raw, String field) {
        String s = stringVal(raw);
        if (s == null || s.isBlank()) {
            throw new ConnectorValidationException(field + " is required");
        }
        return s.trim();
    }

    private static String enc(String val) {
        return URLEncoder.encode(val, StandardCharsets.UTF_8);
    }

    private static String stringVal(Object v) {
        return v != null ? String.valueOf(v) : null;
    }
}
