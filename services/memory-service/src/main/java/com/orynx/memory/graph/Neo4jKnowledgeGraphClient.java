package com.orynx.memory.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Optional Neo4j HTTP transactional Cypher client.
 * Disabled by default (orynx.memory.graph.neo4j.enabled=false); PostgreSQL remains authoritative.
 */
@Component
@Slf4j
public class Neo4jKnowledgeGraphClient implements KnowledgeGraphClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final boolean enabled;
    private final String httpUrl;
    private final String authHeader;
    private final HttpClient httpClient;

    public Neo4jKnowledgeGraphClient(
            @Value("${orynx.memory.graph.neo4j.enabled:false}") boolean enabled,
            @Value("${orynx.memory.graph.neo4j.http-url:http://neo4j:7474}") String httpUrl,
            @Value("${orynx.memory.graph.neo4j.username:neo4j}") String username,
            @Value("${orynx.memory.graph.neo4j.password:}") String password
    ) {
        this.enabled = enabled && password != null && !password.isBlank();
        this.httpUrl = httpUrl.replaceAll("/+$", "");
        this.authHeader = "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + (password != null ? password : "")).getBytes(StandardCharsets.UTF_8));
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public String backendName() {
        return enabled ? "NEO4J" : "POSTGRES_FALLBACK";
    }

    @Override
    public void syncNode(MemoryGraphNodeEntity node) {
        if (!enabled) return;
        String cypher = "MERGE (n:MemoryNode {nodeId: $nodeId}) " +
                "SET n.userId=$userId, n.orgRefId=$orgRefId, n.nodeType=$nodeType, n.label=$label, n.provenanceRef=$prov";
        Map<String, Object> params = Map.of(
                "nodeId", node.getNodeId(),
                "userId", node.getUserId(),
                "orgRefId", node.getOrgRefId() != null ? node.getOrgRefId() : 0L,
                "nodeType", node.getNodeType(),
                "label", node.getLabel(),
                "prov", node.getProvenanceRef() != null ? node.getProvenanceRef() : ""
        );
        sendCypher(cypher, params);
    }

    @Override
    public void syncEdge(MemoryGraphEdgeEntity edge) {
        if (!enabled) return;
        String cypher = "MATCH (a:MemoryNode {nodeId: $src}), (b:MemoryNode {nodeId: $tgt}) " +
                "MERGE (a)-[r:RELATES {edgeId: $edgeId}]->(b) " +
                "SET r.relationType=$rel, r.userId=$userId, r.orgRefId=$orgRefId, r.weight=$weight";
        Map<String, Object> params = Map.of(
                "src", edge.getSourceNodeId(),
                "tgt", edge.getTargetNodeId(),
                "edgeId", edge.getEdgeId(),
                "rel", edge.getRelationType(),
                "userId", edge.getUserId(),
                "orgRefId", edge.getOrgRefId() != null ? edge.getOrgRefId() : 0L,
                "weight", edge.getWeight()
        );
        sendCypher(cypher, params);
    }

    private void sendCypher(String statement, Map<String, Object> parameters) {
        try {
            String body = MAPPER.writeValueAsString(Map.of(
                    "statements", List.of(Map.of("statement", statement, "parameters", parameters))
            ));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(httpUrl + "/db/neo4j/tx/commit"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("Authorization", authHeader)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new IllegalStateException("Neo4j HTTP " + res.statusCode());
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Neo4j sync failed: " + ex.getMessage(), ex);
        }
    }
}
