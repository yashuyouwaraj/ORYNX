package com.orynx.memory.graph;

public interface KnowledgeGraphClient {

    boolean isEnabled();

    String backendName();

    void syncNode(MemoryGraphNodeEntity node);

    void syncEdge(MemoryGraphEdgeEntity edge);
}
