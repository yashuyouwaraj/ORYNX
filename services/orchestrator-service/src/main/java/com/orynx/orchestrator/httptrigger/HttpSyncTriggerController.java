package com.orynx.orchestrator.httptrigger;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/http-triggers")
public class HttpSyncTriggerController {

    private final HttpSyncTriggerService service;

    public HttpSyncTriggerController(HttpSyncTriggerService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public HttpSyncTriggerDtos.HttpTriggerResponse register(
            @RequestBody HttpSyncTriggerDtos.CreateHttpTriggerRequest request
    ) {
        return service.register(request);
    }

    @GetMapping
    public Page<HttpSyncTriggerDtos.HttpTriggerResponse> list(
            @RequestParam(required = false) Long workflowId,
            Pageable pageable
    ) {
        return service.list(workflowId, pageable);
    }

    @GetMapping("/{triggerId}")
    public HttpSyncTriggerDtos.HttpTriggerResponse get(@PathVariable Long triggerId) {
        return service.get(triggerId);
    }

    @PutMapping("/{triggerId}")
    public HttpSyncTriggerDtos.HttpTriggerResponse update(
            @PathVariable Long triggerId,
            @RequestBody HttpSyncTriggerDtos.UpdateHttpTriggerRequest request
    ) {
        return service.update(triggerId, request);
    }

    @PostMapping("/{triggerId}/enable")
    public HttpSyncTriggerDtos.HttpTriggerResponse enable(@PathVariable Long triggerId) {
        return service.setEnabled(triggerId, true);
    }

    @PostMapping("/{triggerId}/disable")
    public HttpSyncTriggerDtos.HttpTriggerResponse disable(@PathVariable Long triggerId) {
        return service.setEnabled(triggerId, false);
    }

    @PostMapping("/{triggerId}/rotate-key")
    public HttpSyncTriggerDtos.HttpTriggerResponse rotateKey(@PathVariable Long triggerId) {
        return service.rotateApiKey(triggerId);
    }

    @DeleteMapping("/{triggerId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long triggerId) {
        service.delete(triggerId);
    }
}
