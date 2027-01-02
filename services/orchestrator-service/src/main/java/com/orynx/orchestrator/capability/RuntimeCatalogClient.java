package com.orynx.orchestrator.capability;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * Fetches live registered RuntimeDescriptor metadata from execution-service.
 * Never hardcodes capability-to-runtime mappings.
 */
@Component
@Slf4j
public class RuntimeCatalogClient {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RuntimeInfo(
            String runtimeId,
            String runtimeType,
            String version,
            String status,
            boolean enabled,
            boolean isolationVerified,
            Set<String> capabilities,
            String description,
            long maxTimeoutMs,
            int maxMemoryMb,
            boolean networkDefaultDisabled,
            String lastHealthStatus,
            String lastFailureCategory
    ) {}

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String executionBaseUrl;
    private final HttpClient httpClient;

    public RuntimeCatalogClient(
            @Value("${EXECUTION_SERVICE_URL:http://localhost:8084}") String executionBaseUrl
    ) {
        this.executionBaseUrl = executionBaseUrl.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1200))
                .build();
    }

    public List<RuntimeInfo> fetchRuntimes(String bearerToken) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(executionBaseUrl + "/api/v1/runtimes"))
                    .timeout(Duration.ofMillis(1500))
                    .GET();
            if (bearerToken != null && !bearerToken.isBlank()) {
                b.header(HttpHeaders.AUTHORIZATION,
                        bearerToken.startsWith("Bearer ") ? bearerToken : "Bearer " + bearerToken);
            }
            HttpResponse<String> res = httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300 || res.body() == null || res.body().isBlank()) {
                return List.of();
            }
            return MAPPER.readValue(res.body(), new TypeReference<>() {});
        } catch (Exception ex) {
            log.debug("Runtime catalog fetch unavailable: {}", ex.getMessage());
            return List.of();
        }
    }
}
