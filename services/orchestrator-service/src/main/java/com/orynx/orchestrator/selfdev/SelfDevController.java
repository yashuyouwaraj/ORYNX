package com.orynx.orchestrator.selfdev;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/agents/selfdev")
@RequiredArgsConstructor
public class SelfDevController {

    private final SelfDevService selfDevService;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(Map.of(
                "enabled", selfDevService.isEnabled(),
                "mandatoryHitl", true,
                "autoMergeAllowed", false
        ));
    }

    @PostMapping("/proposals")
    public ResponseEntity<SelfDevService.SelfDevProposal> submit(
            @RequestBody SelfDevService.SelfDevProposalRequest request
    ) {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return ResponseEntity.ok(selfDevService.submitProposal(userId, request));
    }
}
