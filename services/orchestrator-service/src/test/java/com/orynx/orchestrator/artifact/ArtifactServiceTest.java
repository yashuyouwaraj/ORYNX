package com.orynx.orchestrator.artifact;

import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.agent.org.persistence.MissionEntity;
import com.orynx.orchestrator.agent.org.persistence.MissionEntityRepository;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ArtifactServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void localStorageBlocksPathTraversalAndRoundTrips() {
        LocalObjectStorageClient store = new LocalObjectStorageClient(tempDir.toString());
        assertThrows(SecurityException.class, () -> store.put("../escape.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain"));
        assertThrows(SecurityException.class, () -> store.get("/etc/passwd"));
        assertThrows(SecurityException.class, () -> store.get("org-1\\..\\secret.bin"));
        assertThrows(SecurityException.class, () -> store.exists("a\0b"));

        byte[] data = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        store.put("org-1/art-123.bin", data, "application/json");
        assertTrue(store.exists("org-1/art-123.bin"));
        assertArrayEquals(data, store.get("org-1/art-123.bin"));
        store.delete("org-1/art-123.bin");
        assertFalse(store.exists("org-1/art-123.bin"));
    }

    @Test
    void minioClientProducesValidSigV4AuthorizationHeader() {
        ArtifactProperties props = new ArtifactProperties();
        props.setBackend("minio");
        props.setMinioEndpoint("http://127.0.0.1:9000");
        props.setMinioBucket("orynx-artifacts");
        props.setMinioAccessKey("testkey");
        props.setMinioSecretKey("testsecret");
        props.setMinioRegion("us-east-1");

        MinioObjectStorageClient client = new MinioObjectStorageClient(props);
        HttpRequest req = client.signedRequest(
                "PUT", "/orynx-artifacts/org-1/a.bin", "application/json",
                MinioObjectStorageClient.sha256Hex("{}".getBytes(StandardCharsets.UTF_8)),
                HttpRequest.BodyPublishers.ofString("{}"),
                ZonedDateTime.of(2027, 1, 2, 12, 0, 0, 0, ZoneOffset.UTC)
        );
        String auth = req.headers().firstValue("Authorization").orElse("");
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=testkey/20270102/us-east-1/s3/aws4_request"));
        assertTrue(auth.contains("Signature="));
    }

    @Test
    void artifactServiceEnforcesAuthOwnershipValidationAndIntegrity() {
        ArtifactRepository repo = mock(ArtifactRepository.class);
        EnterpriseService enterprise = mock(EnterpriseService.class);
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        LocalObjectStorageClient store = new LocalObjectStorageClient(tempDir.toString());
        ArtifactProperties props = new ArtifactProperties();
        props.setMaxFileSizeBytes(1024);

        Map<String, ArtifactEntity> db = new HashMap<>();
        when(repo.save(any(ArtifactEntity.class))).thenAnswer(inv -> {
            ArtifactEntity e = inv.getArgument(0);
            db.put(e.getArtifactId(), e);
            return e;
        });
        when(repo.findByArtifactIdAndDeletedAtIsNull(anyString())).thenAnswer(inv ->
                Optional.ofNullable(db.get(inv.<String>getArgument(0)))
                        .filter(e -> e.getDeletedAt() == null));

        when(enterprise.resolveOrgForCreate(10L, "org-a")).thenReturn(100L);
        when(missionRepo.findByMissionId("m-owned")).thenReturn(Optional.of(
                MissionEntity.builder().missionId("m-owned").userId(10L).orgRefId(100L).build()));
        when(missionRepo.findByMissionId("m-other")).thenReturn(Optional.of(
                MissionEntity.builder().missionId("m-other").userId(99L).orgRefId(200L).build()));

        ArtifactService svc = new ArtifactService(repo, store, props, enterprise, missionRepo);

        // Unauthorized missing user
        assertThrows(UnauthorizedException.class, () -> svc.listArtifacts(null, null, null));

        // Filename traversal rejected
        assertThrows(AgentValidationException.class, () -> svc.storeArtifact(
                10L, "org-a", null, null, null, null, "../evil.txt", "text/plain", new byte[]{1}, 7, null));

        // Disallowed content type rejected
        assertThrows(AgentValidationException.class, () -> svc.storeArtifact(
                10L, "org-a", null, null, null, null, "script.sh", "application/x-sh", new byte[]{1}, 7, null));

        // Oversized rejected
        assertThrows(AgentValidationException.class, () -> svc.storeArtifact(
                10L, "org-a", null, null, null, null, "big.txt", "text/plain", new byte[2048], 7, null));

        // Cross-user mission rejected
        assertThrows(UnauthorizedException.class, () -> svc.storeArtifact(
                10L, "org-a", "m-other", null, null, null, "ok.txt", "text/plain", new byte[]{1}, 7, null));

        // Authorized store + download + SHA-256 verification
        byte[] content = "hello orynx artifact".getBytes(StandardCharsets.UTF_8);
        ArtifactDtos.ArtifactResponse saved = svc.storeArtifact(
                10L, "org-a", "m-owned", 1L, 2L, "py_task", "report.txt", "text/plain", content, 14, "{\"k\":\"v\"}");
        assertEquals(MinioObjectStorageClient.sha256Hex(content), saved.sha256Hex());

        // Cross-user download denied
        assertThrows(UnauthorizedException.class, () -> svc.download(99L, saved.artifactId()));

        // Owner download succeeds
        ArtifactDtos.DownloadedArtifact dl = svc.download(10L, saved.artifactId());
        assertArrayEquals(content, dl.content());
        assertEquals("report.txt", dl.fileName());

        // Delete removes object and hides record
        svc.deleteArtifact(10L, saved.artifactId());
        assertThrows(NoSuchElementException.class, () -> svc.getMetadata(10L, saved.artifactId()));
    }

    @Test
    void runtimeEmittedArtifactsPersistWithChecksumAndOwnership() {
        ArtifactRepository repo = mock(ArtifactRepository.class);
        EnterpriseService enterprise = mock(EnterpriseService.class);
        MissionEntityRepository missionRepo = mock(MissionEntityRepository.class);
        LocalObjectStorageClient store = new LocalObjectStorageClient(tempDir.toString());
        ArtifactProperties props = new ArtifactProperties();
        props.setMaxFileSizeBytes(65_536);

        Map<String, ArtifactEntity> db = new HashMap<>();
        when(repo.save(any(ArtifactEntity.class))).thenAnswer(inv -> {
            ArtifactEntity e = inv.getArgument(0);
            db.put(e.getArtifactId(), e);
            return e;
        });
        when(repo.findByArtifactIdAndDeletedAtIsNull(anyString())).thenAnswer(inv ->
                Optional.ofNullable(db.get(inv.<String>getArgument(0))).filter(e -> e.getDeletedAt() == null));
        when(enterprise.resolveOrgForCreate(10L, "org-a")).thenReturn(100L);
        when(missionRepo.findByMissionId("m-rt")).thenReturn(Optional.of(
                MissionEntity.builder().missionId("m-rt").userId(10L).orgRefId(100L).build()));

        ArtifactService svc = new ArtifactService(repo, store, props, enterprise, missionRepo);

        List<Object[]> cases = List.of(
                new Object[]{"py-result.json", "application/json", "{\"answer\":42}".getBytes(StandardCharsets.UTF_8), "py_compute"},
                new Object[]{"docker-id.txt", "text/plain", "uid=10001(sandbox)".getBytes(StandardCharsets.UTF_8), "dk_id"},
                new Object[]{"term-out.txt", "text/plain", "hello-orynx".getBytes(StandardCharsets.UTF_8), "tm_echo"},
                new Object[]{"browser-shot.png", "image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47}, "br_shot"}
        );
        for (Object[] c : cases) {
            String name = (String) c[0];
            String ct = (String) c[1];
            byte[] bytes = (byte[]) c[2];
            String taskKey = (String) c[3];
            ArtifactDtos.ArtifactResponse saved = svc.storeArtifact(
                    10L, "org-a", "m-rt", 10L, 20L, taskKey, name, ct, bytes, 7, "{\"source\":\"runtime\"}");
            assertEquals(MinioObjectStorageClient.sha256Hex(bytes), saved.sha256Hex());
            assertEquals(name, saved.fileName());
            assertThrows(UnauthorizedException.class, () -> svc.download(99L, saved.artifactId()));
            assertArrayEquals(bytes, svc.download(10L, saved.artifactId()).content());
        }
        assertThrows(AgentValidationException.class, () -> svc.storeArtifact(
                10L, "org-a", "m-rt", 10L, 20L, "bad", "../escape.json", "application/json", new byte[]{1}, 7, null));
    }

    @Test
    void runtimeCatalogClientDeserializesDescriptorWithHealthAndUnknownFields() throws Exception {
        String json = """
                {
                  "runtimeId": "python-sandbox-3.12",
                  "runtimeType": "PYTHON",
                  "version": "3.12",
                  "status": "DISABLED",
                  "enabled": false,
                  "isolationVerified": false,
                  "capabilities": ["CODE_EXECUTION", "ARTIFACT_EMISSION"],
                  "description": "Hardened zero-network Python 3.12 container sandbox",
                  "maxTimeoutMs": 15000,
                  "maxMemoryMb": 256,
                  "networkDefaultDisabled": true,
                  "lastHealthStatus": "DISABLED",
                  "lastFailureCategory": null,
                  "futureFieldFromNewerExecutionService": "ignored"
                }
                """;
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.orynx.orchestrator.capability.RuntimeCatalogClient.RuntimeInfo info =
                mapper.readValue(json, com.orynx.orchestrator.capability.RuntimeCatalogClient.RuntimeInfo.class);
        assertEquals("python-sandbox-3.12", info.runtimeId());
        assertEquals("DISABLED", info.lastHealthStatus());
        assertNull(info.lastFailureCategory());
        assertTrue(info.networkDefaultDisabled());
        assertFalse(info.enabled());
    }
}
