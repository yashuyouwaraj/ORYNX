package com.orynx.orchestrator.intelligence;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/intelligence")
@RequiredArgsConstructor
public class WorldIntelligenceController {

    private final WorldIntelligenceService worldIntelligenceService;

    @GetMapping("/world")
    public ResponseEntity<WorldIntelligenceService.WorldIntelSnapshot> getWorld() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return ResponseEntity.ok(worldIntelligenceService.getWorldIntelligence());
    }
}
