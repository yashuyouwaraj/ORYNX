package com.orynx.execution.runtime;

import com.orynx.execution.outbox.ExecutionAdminJwtVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Authenticated read-only endpoint exposing registered execution runtime descriptors.
 * Exposes only safe operational metadata (never secrets, paths, env vars, or raw exceptions).
 */
@RestController
@RequestMapping("/api/v1/runtimes")
@RequiredArgsConstructor
public class RuntimeStatusController {

    private final RuntimeRegistry runtimeRegistry;
    private final ExecutionAdminJwtVerifier jwtVerifier;

    @GetMapping
    public List<RuntimeDescriptor> listRuntimes(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        jwtVerifier.requireAuthenticatedPrincipal(authorizationHeader);
        return runtimeRegistry.listDescriptors();
    }

    @GetMapping("/{runtimeId}")
    public RuntimeDescriptor getRuntime(
            @PathVariable String runtimeId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        jwtVerifier.requireAuthenticatedPrincipal(authorizationHeader);
        return runtimeRegistry.findById(runtimeId)
                .map(ExecutionRuntime::descriptor)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Runtime not found"));
    }
}
