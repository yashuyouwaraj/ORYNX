package com.orynx.memory.graph;

import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class KnowledgeGraphServiceTest {

    @Test
    void enforcesTenantIsolationRedactsSecretsAndFallsBackToPostgres() {
        MemoryGraphNodeRepository nodeRepo = mock(MemoryGraphNodeRepository.class);
        MemoryGraphEdgeRepository edgeRepo = mock(MemoryGraphEdgeRepository.class);
        MemoryGraphOutboxRepository outboxRepo = mock(MemoryGraphOutboxRepository.class);
        KnowledgeGraphClient neo4j = new Neo4jKnowledgeGraphClient(false, "http://neo4j:7474", "neo4j", "");
        ScopeOwnershipVerifier verifier = mock(ScopeOwnershipVerifier.class);

        Map<String, MemoryGraphNodeEntity> nodes = new HashMap<>();
        List<MemoryGraphEdgeEntity> edges = new ArrayList<>();
        List<MemoryGraphOutboxEntity> outbox = new ArrayList<>();

        when(nodeRepo.findByNodeId(anyString())).thenAnswer(inv -> Optional.ofNullable(nodes.get(inv.getArgument(0))));
        when(nodeRepo.save(any())).thenAnswer(inv -> {
            MemoryGraphNodeEntity n = inv.getArgument(0);
            nodes.put(n.getNodeId(), n);
            return n;
        });
        when(nodeRepo.findByUserIdAndOrgRefIdOrderByUpdatedAtDescIdDesc(1L, 100L)).thenAnswer(inv ->
                nodes.values().stream().filter(n -> n.getUserId().equals(1L) && Long.valueOf(100L).equals(n.getOrgRefId())).toList());
        when(edgeRepo.save(any())).thenAnswer(inv -> {
            MemoryGraphEdgeEntity e = inv.getArgument(0);
            edges.add(e);
            return e;
        });
        when(edgeRepo.findByUserIdAndOrgRefIdOrderByCreatedAtDescIdDesc(1L, 100L)).thenReturn(edges);
        when(outboxRepo.save(any())).thenAnswer(inv -> {
            MemoryGraphOutboxEntity o = inv.getArgument(0);
            outbox.add(o);
            return o;
        });
        when(verifier.resolveAuthorizedOrgRefId(1L, "org-a", null, "tok")).thenReturn(100L);
        when(verifier.resolveAuthorizedOrgRefId(2L, "org-a", null, "tok")).thenReturn(null);

        KnowledgeGraphService svc = new KnowledgeGraphService(nodeRepo, edgeRepo, outboxRepo, neo4j, verifier);

        // Secret redaction + upsert
        MemoryGraphNodeEntity a = svc.upsertNode(1L, "tok", new KnowledgeGraphService.UpsertNodeRequest(
                "n1", "org-a", null, "AGENT", "Agent token=supersecret123", "mission:1", null, 3600L));
        assertFalse(a.getLabel().contains("supersecret123"));
        assertTrue(a.getLabel().contains("[REDACTED]"));

        MemoryGraphNodeEntity b = svc.upsertNode(1L, "tok", new KnowledgeGraphService.UpsertNodeRequest(
                "n2", "org-a", null, "MISSION", "Launch", "mission:1", null, null));

        // Cross-org / cross-user denied
        assertThrows(UnauthorizedException.class, () -> svc.getSnapshot(2L, "tok", "org-a", null));
        assertThrows(UnauthorizedException.class, () -> svc.upsertNode(2L, "tok",
                new KnowledgeGraphService.UpsertNodeRequest("n1", null, null, "AGENT", "Hijack", null, null, null)));

        // Link + snapshot uses POSTGRES_FALLBACK
        svc.upsertEdge(1L, "tok", new KnowledgeGraphService.UpsertEdgeRequest(
                "org-a", null, "n1", "n2", "EXECUTED", "mission:1", 1.0, null));
        KnowledgeGraphService.GraphSnapshotResponse snap = svc.getSnapshot(1L, "tok", "org-a", null);
        assertEquals("POSTGRES_FALLBACK", snap.backend());
        assertEquals(2, snap.nodes().size());
        assertEquals(1, snap.edges().size());
        assertEquals(3, outbox.size());
    }
}
