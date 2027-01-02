package com.orynx.orchestrator.artifact;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

@Data
@ConfigurationProperties(prefix = "orynx.artifacts")
public class ArtifactProperties {

    private String backend = "local";
    private String localBaseDir = "./data/artifacts";
    private long maxFileSizeBytes = 10L * 1024L * 1024L;
    private int defaultRetentionDays = 30;
    private String allowedContentTypes = String.join(",",
            "text/plain",
            "text/csv",
            "text/markdown",
            "text/html",
            "application/json",
            "application/xml",
            "application/pdf",
            "application/octet-stream",
            "application/zip",
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/svg+xml"
    );

    private String minioEndpoint = "";
    private String minioBucket = "orynx-artifacts";
    private String minioAccessKey = "";
    private String minioSecretKey = "";
    private String minioRegion = "us-east-1";

    public Set<String> parsedAllowedContentTypes() {
        if (allowedContentTypes == null || allowedContentTypes.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        Arrays.stream(allowedContentTypes.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .forEach(out::add);
        return Collections.unmodifiableSet(out);
    }
}
