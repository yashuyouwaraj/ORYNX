package com.orynx.orchestrator.command;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/ai")
@RequiredArgsConstructor
public class CommandIntelligenceController {

    private final CommandIntelligenceService commandService;

    @PostMapping("/command")
    public ResponseEntity<CommandIntelligenceService.CommandResponse> command(
            @RequestBody CommandIntelligenceService.CommandRequest request
    ) {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return ResponseEntity.ok(commandService.interpret(userId, request));
    }
}
