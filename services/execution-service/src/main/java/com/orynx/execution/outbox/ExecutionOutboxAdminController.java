package com.orynx.execution.outbox;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Step 34: ADMIN-only REST control plane for execution-service transactional outbox
 * inspection and audited single-event dead-letter replay.
 */
@RestController
@RequestMapping("/api/v1/admin/outbox/execution")
@RequiredArgsConstructor
public class ExecutionOutboxAdminController {

    private final ExecutionOutboxAdminService adminService;
    private final ExecutionAdminJwtVerifier jwtVerifier;

    @GetMapping("/summary")
    public ExecutionOutboxAdminDtos.ExecutionOutboxSummaryResponse getSummary(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        jwtVerifier.requireAdminPrincipal(authorizationHeader);
        return adminService.getSummary();
    }

    @GetMapping("/events")
    public ExecutionOutboxAdminDtos.ExecutionOutboxEventPageResponse listEvents(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "topic", required = false) String topic,
            @RequestParam(value = "aggregateId", required = false) String aggregateId,
            @RequestParam(value = "eventType", required = false) String eventType,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        jwtVerifier.requireAdminPrincipal(authorizationHeader);
        return adminService.listEvents(status, topic, aggregateId, eventType, page, size);
    }

    @GetMapping("/events/{eventId}/replay-audit")
    public List<ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto> getReplayAudit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @PathVariable("eventId") String eventId
    ) {
        jwtVerifier.requireAdminPrincipal(authorizationHeader);
        return adminService.getReplayAudit(eventId);
    }

    @PostMapping("/events/{eventId}/replay")
    public ExecutionOutboxAdminDtos.ExecutionOutboxReplayAuditDto replayEvent(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @PathVariable("eventId") String eventId,
            @Valid @RequestBody ExecutionOutboxAdminDtos.ExecutionOutboxReplayRequest request
    ) {
        ExecutionAdminJwtVerifier.AdminPrincipal principal = jwtVerifier.requireAdminPrincipal(authorizationHeader);
        return adminService.replayEvent(eventId, request != null ? request.getReason() : null, principal);
    }
}
