package com.orynx.orchestrator.outbox;

import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Step 34: ADMIN-only REST control plane for orchestrator transactional outbox inspection
 * and audited single-event dead-letter replay.
 */
@RestController
@RequestMapping("/api/v1/admin/outbox/orchestrator")
@RequiredArgsConstructor
public class OrchestratorOutboxAdminController {

    private final OrchestratorOutboxAdminService adminService;
    private final OrchestratorJwtService jwtService;

    @GetMapping("/summary")
    public OrchestratorOutboxAdminDtos.OutboxSummaryResponse getSummary(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        jwtService.requireAdminPrincipal(authorizationHeader);
        return adminService.getSummary();
    }

    @GetMapping("/events")
    public OrchestratorOutboxAdminDtos.OutboxEventPageResponse listEvents(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "topic", required = false) String topic,
            @RequestParam(value = "aggregateId", required = false) String aggregateId,
            @RequestParam(value = "eventType", required = false) String eventType,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        jwtService.requireAdminPrincipal(authorizationHeader);
        return adminService.listEvents(status, topic, aggregateId, eventType, page, size);
    }

    @GetMapping("/events/{eventId}/replay-audit")
    public List<OrchestratorOutboxAdminDtos.OutboxReplayAuditDto> getReplayAudit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @PathVariable("eventId") String eventId
    ) {
        jwtService.requireAdminPrincipal(authorizationHeader);
        return adminService.getReplayAudit(eventId);
    }

    @PostMapping("/events/{eventId}/replay")
    public OrchestratorOutboxAdminDtos.OutboxReplayAuditDto replayEvent(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @PathVariable("eventId") String eventId,
            @Valid @RequestBody OrchestratorOutboxAdminDtos.OutboxReplayRequest request
    ) {
        OrchestratorJwtService.AdminPrincipal principal = jwtService.requireAdminPrincipal(authorizationHeader);
        return adminService.replayEvent(eventId, request != null ? request.getReason() : null, principal);
    }
}
