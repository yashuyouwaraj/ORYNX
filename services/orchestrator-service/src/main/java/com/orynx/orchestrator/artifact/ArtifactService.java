package com.orynx.orchestrator.artifact;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.persistence.MissionEntity;
import com.orynx.orchestrator.agent.org.persistence.MissionEntityRepository;
import com.orynx.orchestrator.artifact.ArtifactDtos.ArtifactResponse;
import com.orynx.orchestrator.artifact.ArtifactDtos.DownloadedArtifact;
import com.orynx.orchestrator.artifact.ArtifactDtos.UploadArtifactJsonRequest;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Authoritative mission & execution artifact management service.
 * Enforces tenant/org/mission ownership, safe filenames, size & content-type limits,
 * SHA-256 integrity, and authenticated-only access.
 */
@Service
@Slf4j
public class ArtifactService {

    private static final Pattern SAFE_FILENAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9._ -]{0,199}$");

    private final ArtifactRepository artifactRepository;
    private final ObjectStorageClient storageClient;
    private final ArtifactProperties properties;
    private final EnterpriseService enterpriseService;
    private final MissionEntityRepository missionRepository;

    @Autowired
    public ArtifactService(
            ArtifactRepository artifactRepository,
            ObjectStorageClient storageClient,
            ArtifactProperties properties,
            @Autowired(required = false) EnterpriseService enterpriseService,
            @Autowired(required = false) MissionEntityRepository missionRepository
    ) {
        this.artifactRepository = artifactRepository;
        this.storageClient = storageClient;
        this.properties = properties != null ? properties : new ArtifactProperties();
        this.enterpriseService = enterpriseService;
        this.missionRepository = missionRepository;
    }

    @Transactional
    public ArtifactResponse uploadJson(Long userId, UploadArtifactJsonRequest req) {
        requireUserId(userId);
        if (req == null) {
            throw new AgentValidationException("Artifact upload request is required");
        }
        byte[] bytes;
        if (req.contentBase64() != null && !req.contentBase64().isBlank()) {
            try {
                bytes = Base64.getDecoder().decode(req.contentBase64().trim());
            } catch (IllegalArgumentException ex) {
                throw new AgentValidationException("Invalid base64 content");
            }
        } else if (req.contentText() != null) {
            bytes = req.contentText().getBytes(StandardCharsets.UTF_8);
        } else {
            throw new AgentValidationException("Either contentBase64 or contentText must be provided");
        }
        return storeArtifact(
                userId, req.orgKey(), req.missionId(), req.workflowId(), req.executionId(),
                req.taskKey(), req.fileName(), req.contentType(), bytes, req.retentionDays(), req.metadataJson()
        );
    }

    @Transactional
    public ArtifactResponse storeArtifact(
            Long userId,
            String orgKey,
            String missionId,
            Long workflowId,
            Long executionId,
            String taskKey,
            String rawFileName,
            String rawContentType,
            byte[] content,
            Integer retentionDays,
            String metadataJson
    ) {
        requireUserId(userId);
        String fileName = validateFileName(rawFileName);
        String contentType = validateContentType(rawContentType);
        byte[] safeBytes = content != null ? content : new byte[0];
        if (safeBytes.length > properties.getMaxFileSizeBytes()) {
            throw new AgentValidationException(
                    "Artifact exceeds maximum size of " + properties.getMaxFileSizeBytes() + " bytes"
            );
        }

        Long orgRefId = null;
        if (enterpriseService != null) {
            orgRefId = enterpriseService.resolveOrgForCreate(userId, orgKey);
        }

        if (missionId != null && !missionId.isBlank()) {
            verifyMissionOwnership(userId, orgRefId, missionId.trim());
        }

        String artifactId = "art-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String storageKey = (orgRefId != null ? "org-" + orgRefId : "user-" + userId)
                + "/" + artifactId + ".bin";
        String sha256 = MinioObjectStorageClient.sha256Hex(safeBytes);
        int effRetention = retentionDays != null && retentionDays >= 1
                ? Math.min(retentionDays, 3650)
                : Math.max(1, properties.getDefaultRetentionDays());
        long now = System.currentTimeMillis();
        long expiresAt = now + effRetention * 86_400_000L;

        storageClient.put(storageKey, safeBytes, contentType);

        ArtifactEntity saved = artifactRepository.save(ArtifactEntity.builder()
                .artifactId(artifactId)
                .userId(userId)
                .orgRefId(orgRefId)
                .missionId(missionId != null && !missionId.isBlank() ? missionId.trim() : null)
                .workflowId(workflowId)
                .executionId(executionId)
                .taskKey(taskKey != null && !taskKey.isBlank() ? taskKey.trim() : null)
                .fileName(fileName)
                .contentType(contentType)
                .sizeBytes((long) safeBytes.length)
                .sha256Hex(sha256)
                .storageBackend(storageClient.backendName())
                .storageKey(storageKey)
                .retentionDays(effRetention)
                .expiresAt(expiresAt)
                .metadataJson(metadataJson)
                .createdAt(now)
                .updatedAt(now)
                .build());

        return toResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<ArtifactResponse> listArtifacts(Long userId, String orgKey, String missionId) {
        requireUserId(userId);
        List<ArtifactEntity> rows;
        if (missionId != null && !missionId.isBlank()) {
            rows = artifactRepository.findByUserIdAndMissionIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(
                    userId, missionId.trim());
        } else if (enterpriseService != null) {
            EnterpriseService.OrgListScope scope = enterpriseService.resolveListScope(userId, orgKey);
            if (scope.filterByOrgs()) {
                rows = scope.orgRefIds().isEmpty()
                        ? List.of()
                        : artifactRepository.findByUserIdAndOrgRefIdInAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(
                                userId, scope.orgRefIds());
            } else {
                rows = artifactRepository.findByUserIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(userId);
            }
        } else {
            rows = artifactRepository.findByUserIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(userId);
        }
        return rows.stream().map(ArtifactService::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public ArtifactResponse getMetadata(Long userId, String artifactId) {
        return toResponse(requireAuthorized(userId, artifactId));
    }

    @Transactional(readOnly = true)
    public DownloadedArtifact download(Long userId, String artifactId) {
        ArtifactEntity entity = requireAuthorized(userId, artifactId);
        byte[] content = storageClient.get(entity.getStorageKey());
        return new DownloadedArtifact(entity.getFileName(), entity.getContentType(), entity.getSha256Hex(), content);
    }

    @Transactional
    public void deleteArtifact(Long userId, String artifactId) {
        ArtifactEntity entity = requireAuthorized(userId, artifactId);
        long now = System.currentTimeMillis();
        entity.setDeletedAt(now);
        entity.setUpdatedAt(now);
        artifactRepository.save(entity);
        storageClient.delete(entity.getStorageKey());
    }

    private ArtifactEntity requireAuthorized(Long userId, String artifactId) {
        requireUserId(userId);
        ArtifactEntity entity = artifactRepository.findByArtifactIdAndDeletedAtIsNull(artifactId)
                .orElseThrow(() -> new NoSuchElementException("Artifact not found: " + artifactId));
        if (!Objects.equals(entity.getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for artifact: " + artifactId);
        }
        if (enterpriseService != null && entity.getOrgRefId() != null) {
            enterpriseService.verifyOrgAccess(userId, entity.getOrgRefId(), false);
        }
        return entity;
    }

    private void verifyMissionOwnership(Long userId, Long orgRefId, String missionId) {
        if (missionRepository == null) {
            return;
        }
        MissionEntity mission = missionRepository.findByMissionId(missionId)
                .orElseThrow(() -> new UnauthorizedException("Mission not found or inaccessible: " + missionId));
        if (!Objects.equals(mission.getUserId(), userId)) {
            throw new UnauthorizedException("Access denied for mission: " + missionId);
        }
        if (mission.getOrgRefId() != null && orgRefId != null && !Objects.equals(mission.getOrgRefId(), orgRefId)) {
            throw new UnauthorizedException("Artifact organization does not match mission organization");
        }
    }

    static String validateFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new AgentValidationException("fileName is required");
        }
        String trimmed = raw.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains("\0")) {
            throw new AgentValidationException("Unsafe fileName: path traversal characters are prohibited");
        }
        if (!SAFE_FILENAME.matcher(trimmed).matches()) {
            throw new AgentValidationException("fileName contains disallowed characters or exceeds 200 chars");
        }
        return trimmed;
    }

    String validateContentType(String raw) {
        String normalized = (raw == null || raw.isBlank())
                ? "application/octet-stream"
                : raw.split(";")[0].trim().toLowerCase(Locale.ROOT);
        Set<String> allowed = properties.parsedAllowedContentTypes();
        if (!allowed.isEmpty() && !allowed.contains(normalized)) {
            throw new AgentValidationException("Content type is not permitted: " + normalized);
        }
        return normalized;
    }

    private static void requireUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static ArtifactResponse toResponse(ArtifactEntity e) {
        return new ArtifactResponse(
                e.getArtifactId(),
                e.getOrgRefId(),
                e.getMissionId(),
                e.getWorkflowId(),
                e.getExecutionId(),
                e.getTaskKey(),
                e.getFileName(),
                e.getContentType(),
                e.getSizeBytes(),
                e.getSha256Hex(),
                e.getStorageBackend(),
                e.getRetentionDays(),
                e.getExpiresAt(),
                e.getMetadataJson(),
                e.getCreatedAt(),
                e.getUpdatedAt()
        );
    }
}
