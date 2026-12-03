package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.memory.dto.MemoryEntryResponse;
import com.orynx.orchestrator.memory.dto.UpsertMemoryRequest;
import com.orynx.orchestrator.memory.dto.UpsertMemoryResult;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/memory")
public class OrganizationalMemoryController {

    private final OrganizationalMemoryService memoryService;

    public OrganizationalMemoryController(OrganizationalMemoryService memoryService) {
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
}
