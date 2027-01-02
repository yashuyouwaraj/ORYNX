package com.orynx.memory.graph;

import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.security.MemoryUserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/memory/graph")
@RequiredArgsConstructor
public class GraphController {

    private final KnowledgeGraphService graphService;

    @PostMapping("/nodes")
    public ResponseEntity<MemoryGraphNodeEntity> upsertNode(
            @RequestBody KnowledgeGraphService.UpsertNodeRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(graphService.upsertNode(requireUserId(), MemoryUserContext.getBearerToken(), request));
    }

    @PostMapping("/edges")
    public ResponseEntity<MemoryGraphEdgeEntity> upsertEdge(
            @RequestBody KnowledgeGraphService.UpsertEdgeRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(graphService.upsertEdge(requireUserId(), MemoryUserContext.getBearerToken(), request));
    }

    @GetMapping
    public ResponseEntity<KnowledgeGraphService.GraphSnapshotResponse> getSnapshot(
            @RequestParam(value = "orgKey", required = false) String orgKey,
            @RequestParam(value = "orgRefId", required = false) Long orgRefId
    ) {
        return ResponseEntity.ok(graphService.getSnapshot(requireUserId(), MemoryUserContext.getBearerToken(), orgKey, orgRefId));
    }

    private Long requireUserId() {
        Long userId = MemoryUserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
