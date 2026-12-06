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

    @PostMapping("/internal/snapshots")
    public ResponseEntity<ExecutionMemoryBundleResponse> buildExecutionSnapshot(
            @RequestBody ExecutionSnapshotRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        return ResponseEntity.ok(memoryService.buildExecutionMemoryBundle(request, extractBearer(authorizationHeader)));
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
