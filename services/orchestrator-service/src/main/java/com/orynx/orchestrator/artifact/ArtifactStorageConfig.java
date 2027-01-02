package com.orynx.orchestrator.artifact;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ArtifactProperties.class)
public class ArtifactStorageConfig {

    @Bean
    public ObjectStorageClient objectStorageClient(ArtifactProperties properties) {
        String backend = properties.getBackend() != null ? properties.getBackend().trim().toLowerCase() : "local";
        if ("minio".equals(backend)) {
            return new MinioObjectStorageClient(properties);
        }
        return new LocalObjectStorageClient(properties.getLocalBaseDir());
    }
}
