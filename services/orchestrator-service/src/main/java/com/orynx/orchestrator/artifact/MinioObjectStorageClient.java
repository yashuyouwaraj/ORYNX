package com.orynx.orchestrator.artifact;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Lightweight S3/MinIO object storage client using JDK HttpClient + AWS SigV4 (zero AWS SDK bloat).
 * Activated only when orynx.artifacts.backend=minio.
 */
public class MinioObjectStorageClient implements ObjectStorageClient {

    private static final DateTimeFormatter AMZ_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final DateTimeFormatter DATE_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final URI endpoint;
    private final String bucket;
    private final String accessKey;
    private final String secretKey;
    private final String region;
    private final HttpClient httpClient;

    public MinioObjectStorageClient(ArtifactProperties props) {
        if (props.getMinioEndpoint() == null || props.getMinioEndpoint().isBlank()) {
            throw new IllegalArgumentException("orynx.artifacts.minio-endpoint is required when backend=minio");
        }
        if (props.getMinioAccessKey() == null || props.getMinioAccessKey().isBlank()
                || props.getMinioSecretKey() == null || props.getMinioSecretKey().isBlank()) {
            throw new IllegalArgumentException("MinIO accessKey and secretKey are required when backend=minio");
        }
        this.endpoint = URI.create(props.getMinioEndpoint().replaceAll("/+$", ""));
        this.bucket = props.getMinioBucket();
        this.accessKey = props.getMinioAccessKey();
        this.secretKey = props.getMinioSecretKey();
        this.region = props.getMinioRegion() != null && !props.getMinioRegion().isBlank()
                ? props.getMinioRegion() : "us-east-1";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public String backendName() {
        return "MINIO";
    }

    @Override
    public void put(String storageKey, byte[] content, String contentType) {
        validateKey(storageKey);
        String payloadHash = sha256Hex(content);
        String path = "/" + bucket + "/" + storageKey;
        HttpRequest req = signedRequest("PUT", path, contentType, payloadHash,
                HttpRequest.BodyPublishers.ofByteArray(content), ZonedDateTime.now(ZoneOffset.UTC));
        sendExpectOk(req, 200, 204);
    }

    @Override
    public byte[] get(String storageKey) {
        validateKey(storageKey);
        String path = "/" + bucket + "/" + storageKey;
        HttpRequest req = signedRequest("GET", path, null, sha256Hex(new byte[0]),
                HttpRequest.BodyPublishers.noBody(), ZonedDateTime.now(ZoneOffset.UTC));
        try {
            HttpResponse<byte[]> res = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() == 404) {
                throw new IllegalArgumentException("Artifact object not found");
            }
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new IllegalStateException("MinIO GET failed with HTTP " + res.statusCode());
            }
            return res.body();
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to retrieve artifact from MinIO", ex);
        }
    }

    @Override
    public void delete(String storageKey) {
        validateKey(storageKey);
        String path = "/" + bucket + "/" + storageKey;
        HttpRequest req = signedRequest("DELETE", path, null, sha256Hex(new byte[0]),
                HttpRequest.BodyPublishers.noBody(), ZonedDateTime.now(ZoneOffset.UTC));
        sendExpectOk(req, 200, 204, 404);
    }

    @Override
    public boolean exists(String storageKey) {
        validateKey(storageKey);
        String path = "/" + bucket + "/" + storageKey;
        HttpRequest req = signedRequest("HEAD", path, null, sha256Hex(new byte[0]),
                HttpRequest.BodyPublishers.noBody(), ZonedDateTime.now(ZoneOffset.UTC));
        try {
            HttpResponse<Void> res = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            return res.statusCode() >= 200 && res.statusCode() < 300;
        } catch (Exception ex) {
            return false;
        }
    }

    HttpRequest signedRequest(
            String method,
            String canonicalUri,
            String contentType,
            String payloadHash,
            HttpRequest.BodyPublisher body,
            ZonedDateTime nowUtc
    ) {
        String amzDate = AMZ_DATE_FMT.format(nowUtc);
        String dateStamp = DATE_STAMP_FMT.format(nowUtc);
        String host = endpoint.getPort() > 0 ? endpoint.getHost() + ":" + endpoint.getPort() : endpoint.getHost();

        TreeMap<String, String> headers = new TreeMap<>();
        headers.put("host", host);
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", amzDate);
        if (contentType != null && !contentType.isBlank()) {
            headers.put("content-type", contentType);
        }

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            canonicalHeaders.append(e.getKey()).append(':').append(e.getValue().trim()).append('\n');
            if (!signedHeaders.isEmpty()) signedHeaders.append(';');
            signedHeaders.append(e.getKey());
        }

        String canonicalRequest = method + "\n" + canonicalUri + "\n\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
        String scope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        byte[] signingKey = deriveSigningKey(secretKey, dateStamp, region, "s3");
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + canonicalUri))
                .timeout(Duration.ofSeconds(15))
                .header("x-amz-content-sha256", payloadHash)
                .header("x-amz-date", amzDate)
                .header("Authorization", authorization)
                .method(method, body);
        if (contentType != null && !contentType.isBlank()) {
            builder.header("Content-Type", contentType);
        }
        return builder.build();
    }

    private void sendExpectOk(HttpRequest req, int... okCodes) {
        try {
            HttpResponse<Void> res = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            for (int code : okCodes) {
                if (res.statusCode() == code) return;
            }
            throw new IllegalStateException("MinIO " + req.method() + " failed with HTTP " + res.statusCode());
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("MinIO request failed: " + req.method(), ex);
        }
    }

    private static void validateKey(String key) {
        if (key == null || key.isBlank() || key.contains("..") || key.contains("\\")
                || key.contains("\0") || key.startsWith("/")) {
            throw new SecurityException("Invalid object storage key");
        }
    }

    private static byte[] deriveSigningKey(String secret, String dateStamp, String region, String service) {
        byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
