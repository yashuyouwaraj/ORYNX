package com.orynx.memory.controller;

import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.dto.ExecutionMemoryBundleResponse;
import com.orynx.memory.dto.ExecutionSnapshotRequest;
import com.orynx.memory.dto.InternalUpsertMemoryRequest;
import com.orynx.memory.dto.MemoryEntryResponse;
import com.orynx.memory.dto.UpsertMemoryRequest;
import com.orynx.memory.dto.UpsertMemoryResult;
import com.orynx.memory.service.MemoryService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/memory")
public class MemoryController {

    private final MemoryService memoryService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.memory.semantic.SemanticMemoryService semanticMemoryService;

    public MemoryController(MemoryService memoryService) {
        this.memoryService = memoryService;
    }

    @PutMapping
    public ResponseEntity<MemoryEntryResponse> upsert(@RequestBody UpsertMemoryRequest request) {
        UpsertMemoryResult result = memoryService.upsert(request);
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.entry());
    }

    @GetMapping
    public ResponseEntity<Page<MemoryEntryResponse>> list(
            @RequestParam(required = false) MemoryScope scope,
            @RequestParam(required = false) String scopeKey,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String sourceAgentKey,
            @RequestParam(required = false) String keyPrefix,
            Pageable pageable
    ) {
        return ResponseEntity.ok(memoryService.list(scope, scopeKey, tag, sourceAgentKey, keyPrefix, pageable));
    }

    @GetMapping("/lookup")
    public ResponseEntity<MemoryEntryResponse> lookup(
            @RequestParam MemoryScope scope,
            @RequestParam(required = false) String scopeKey,
            @RequestParam String memoryKey
    ) {
        return ResponseEntity.ok(memoryService.lookup(scope, scopeKey, memoryKey));
    }

    @GetMapping("/{id}")
    public ResponseEntity<MemoryEntryResponse> getById(@PathVariable Long id) {
        return ResponseEntity.ok(memoryService.getById(id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        memoryService.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/search/semantic")
    public ResponseEntity<com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchResponse> searchSemantic(
            @RequestBody com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchRequest request
    ) {
        if (semanticMemoryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(semanticMemoryService.search(request));
    }

    @PostMapping("/reindex")
    public ResponseEntity<com.orynx.memory.semantic.SemanticMemoryDtos.ReindexResponse> reindex(
            @RequestParam(required = false) String orgKey,
            @RequestParam(required = false) Long orgRefId
    ) {
        if (semanticMemoryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(semanticMemoryService.reindexCurrentUser(orgKey, orgRefId));
    }

    @GetMapping("/semantic/status")
    public ResponseEntity<com.orynx.memory.semantic.SemanticMemoryDtos.SemanticIndexStatusResponse> semanticStatus(
            @RequestParam(required = false) String orgKey,
            @RequestParam(required = false) Long orgRefId
    ) {
        if (semanticMemoryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(semanticMemoryService.getStatusForCurrentUser(orgKey, orgRefId));
    }

    @GetMapping("/internal/semantic/status")
    public ResponseEntity<com.orynx.memory.semantic.SemanticMemoryDtos.SemanticIndexStatusResponse> semanticStatusGlobal() {
        if (semanticMemoryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(semanticMemoryService.getGlobalStatus());
    }

    @PostMapping("/internal/snapshots")
    public ResponseEntity<ExecutionMemoryBundleResponse> buildExecutionSnapshot(
            @RequestBody ExecutionSnapshotRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        return ResponseEntity.ok(memoryService.buildExecutionMemoryBundle(request, extractBearer(authorizationHeader)));
    }

    @PostMapping("/internal/search/semantic")
    public ResponseEntity<com.orynx.memory.semantic.SemanticMemoryDtos.SemanticSearchResponse> searchSemanticInternal(
            @RequestBody com.orynx.memory.semantic.SemanticMemoryDtos.InternalSemanticSearchRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        if (semanticMemoryService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(semanticMemoryService.searchForUser(
                request != null ? request.userId() : null,
                request != null ? request.search() : null,
                extractBearer(authorizationHeader)
        ));
    }

    @PutMapping("/internal/entries")
    public ResponseEntity<MemoryEntryResponse> upsertInternal(
            @RequestBody InternalUpsertMemoryRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        UpsertMemoryResult result = memoryService.upsertInternal(request, extractBearer(authorizationHeader));
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(result.entry());
    }

    private static String extractBearer(String authorizationHeader) {
        if (authorizationHeader != null && authorizationHeader.startsWith("Bearer ")) {
            String trimmed = authorizationHeader.substring(7).trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return null;
    }
}
