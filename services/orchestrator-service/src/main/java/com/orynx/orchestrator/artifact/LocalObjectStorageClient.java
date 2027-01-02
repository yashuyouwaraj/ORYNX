package com.orynx.orchestrator.artifact;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * Local development object storage fallback with strict canonical path-traversal enforcement.
 */
@Slf4j
public class LocalObjectStorageClient implements ObjectStorageClient {

    private final Path baseDir;

    public LocalObjectStorageClient(String baseDirPath) {
        try {
            Path p = Paths.get(baseDirPath != null && !baseDirPath.isBlank() ? baseDirPath : "./data/artifacts")
                    .toAbsolutePath()
                    .normalize();
            Files.createDirectories(p);
            this.baseDir = p.toRealPath();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to initialize local artifact storage directory", ex);
        }
    }

    @Override
    public String backendName() {
        return "LOCAL";
    }

    @Override
    public void put(String storageKey, byte[] content, String contentType) {
        Path target = resolveSafe(storageKey);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to write artifact object", ex);
        }
    }

    @Override
    public byte[] get(String storageKey) {
        Path target = resolveSafe(storageKey);
        try {
            if (!Files.exists(target)) {
                throw new IllegalArgumentException("Artifact object not found");
            }
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read artifact object", ex);
        }
    }

    @Override
    public void delete(String storageKey) {
        Path target = resolveSafe(storageKey);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            log.warn("Failed to delete local artifact object key={}: {}", storageKey, ex.getMessage());
        }
    }

    @Override
    public boolean exists(String storageKey) {
        return Files.exists(resolveSafe(storageKey));
    }

    Path resolveSafe(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            throw new IllegalArgumentException("storageKey must not be blank");
        }
        if (storageKey.contains("\0") || storageKey.contains("..") || storageKey.contains("\\")
                || storageKey.startsWith("/")) {
            throw new SecurityException("Invalid storageKey: path traversal rejected");
        }
        Path candidate = baseDir.resolve(storageKey).normalize();
        if (!candidate.startsWith(baseDir)) {
            throw new SecurityException("Invalid storageKey: escapes artifact storage root");
        }
        return candidate;
    }
}
