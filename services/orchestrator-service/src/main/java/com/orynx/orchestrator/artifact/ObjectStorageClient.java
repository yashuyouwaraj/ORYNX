package com.orynx.orchestrator.artifact;

public interface ObjectStorageClient {

    String backendName();

    void put(String storageKey, byte[] content, String contentType);

    byte[] get(String storageKey);

    void delete(String storageKey);

    boolean exists(String storageKey);
}
