package com.orynx.orchestrator.artifact;

public final class ArtifactDtos {

    private ArtifactDtos() {}

    public record UploadArtifactJsonRequest(
            String orgKey,
            String missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String fileName,
            String contentType,
            String contentBase64,
            String contentText,
            Integer retentionDays,
            String metadataJson
    ) {}

    public record ArtifactResponse(
            String artifactId,
            Long orgRefId,
            String missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String fileName,
            String contentType,
            Long sizeBytes,
            String sha256Hex,
            String storageBackend,
            Integer retentionDays,
            Long expiresAt,
            String metadataJson,
            Long createdAt,
            Long updatedAt
    ) {}

    public record DownloadedArtifact(
            String fileName,
            String contentType,
            String sha256Hex,
            byte[] content
    ) {}
}
