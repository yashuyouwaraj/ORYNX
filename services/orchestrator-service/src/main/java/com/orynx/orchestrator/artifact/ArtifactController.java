package com.orynx.orchestrator.artifact;

import com.orynx.orchestrator.artifact.ArtifactDtos.ArtifactResponse;
import com.orynx.orchestrator.artifact.ArtifactDtos.DownloadedArtifact;
import com.orynx.orchestrator.artifact.ArtifactDtos.UploadArtifactJsonRequest;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/v1/artifacts")
@RequiredArgsConstructor
public class ArtifactController {

    private final ArtifactService artifactService;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ArtifactResponse> uploadJson(@RequestBody UploadArtifactJsonRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(artifactService.uploadJson(requireUserId(), request));
    }

    @PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ArtifactResponse> uploadMultipart(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "orgKey", required = false) String orgKey,
            @RequestParam(value = "missionId", required = false) String missionId,
            @RequestParam(value = "workflowId", required = false) Long workflowId,
            @RequestParam(value = "executionId", required = false) Long executionId,
            @RequestParam(value = "taskKey", required = false) String taskKey,
            @RequestParam(value = "retentionDays", required = false) Integer retentionDays
    ) throws IOException {
        ArtifactResponse created = artifactService.storeArtifact(
                requireUserId(), orgKey, missionId, workflowId, executionId, taskKey,
                file.getOriginalFilename(), file.getContentType(), file.getBytes(), retentionDays, null
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    public ResponseEntity<List<ArtifactResponse>> listArtifacts(
            @RequestParam(value = "orgKey", required = false) String orgKey,
            @RequestParam(value = "missionId", required = false) String missionId
    ) {
        return ResponseEntity.ok(artifactService.listArtifacts(requireUserId(), orgKey, missionId));
    }

    @GetMapping("/{artifactId}")
    public ResponseEntity<ArtifactResponse> getMetadata(@PathVariable String artifactId) {
        try {
            return ResponseEntity.ok(artifactService.getMetadata(requireUserId(), artifactId));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{artifactId}/download")
    public ResponseEntity<byte[]> download(@PathVariable String artifactId) {
        try {
            DownloadedArtifact art = artifactService.download(requireUserId(), artifactId);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + art.fileName().replace("\"", "") + "\"")
                    .header("X-Content-Type-Options", "nosniff")
                    .header("X-Artifact-SHA256", art.sha256Hex())
                    .contentType(MediaType.parseMediaType(art.contentType()))
                    .body(art.content());
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @DeleteMapping("/{artifactId}")
    public ResponseEntity<Void> delete(@PathVariable String artifactId) {
        try {
            artifactService.deleteArtifact(requireUserId(), artifactId);
            return ResponseEntity.noContent().build();
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
