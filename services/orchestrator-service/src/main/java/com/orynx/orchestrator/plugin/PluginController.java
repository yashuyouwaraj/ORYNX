package com.orynx.orchestrator.plugin;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.plugin.PluginDtos.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/v1/plugins")
@RequiredArgsConstructor
public class PluginController {

    private final PluginService pluginService;

    @PostMapping
    public ResponseEntity<PluginResponse> register(@RequestBody RegisterPluginRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(pluginService.registerPlugin(requireUserId(), request));
    }

    @GetMapping
    public ResponseEntity<List<PluginResponse>> listCatalog(
            @RequestParam(value = "orgKey", required = false) String orgKey
    ) {
        return ResponseEntity.ok(pluginService.listCatalog(requireUserId(), orgKey));
    }

    @PostMapping("/{pluginKey}/install")
    public ResponseEntity<PluginResponse> install(
            @PathVariable String pluginKey,
            @RequestBody(required = false) InstallPluginRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization
    ) {
        try {
            return ResponseEntity.ok(pluginService.installPlugin(requireUserId(), pluginKey, request, authorization));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping("/{pluginKey}/activate")
    public ResponseEntity<PluginResponse> activate(
            @PathVariable String pluginKey,
            @RequestParam(value = "orgKey", required = false) String orgKey
    ) {
        try {
            return ResponseEntity.ok(pluginService.setInstallationStatus(requireUserId(), pluginKey, orgKey, "ACTIVE"));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @PostMapping("/{pluginKey}/deactivate")
    public ResponseEntity<PluginResponse> deactivate(
            @PathVariable String pluginKey,
            @RequestParam(value = "orgKey", required = false) String orgKey
    ) {
        try {
            return ResponseEntity.ok(pluginService.setInstallationStatus(requireUserId(), pluginKey, orgKey, "DISABLED"));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @DeleteMapping("/{pluginKey}/install")
    public ResponseEntity<PluginResponse> uninstall(
            @PathVariable String pluginKey,
            @RequestParam(value = "orgKey", required = false) String orgKey
    ) {
        try {
            return ResponseEntity.ok(pluginService.setInstallationStatus(requireUserId(), pluginKey, orgKey, "UNINSTALLED"));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.notFound().build();
        }
    }

    @GetMapping("/{pluginKey}/audit")
    public ResponseEntity<List<PluginAuditResponse>> audit(@PathVariable String pluginKey) {
        return ResponseEntity.ok(pluginService.listAudit(requireUserId(), pluginKey));
    }

    private Long requireUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
        return userId;
    }
}
