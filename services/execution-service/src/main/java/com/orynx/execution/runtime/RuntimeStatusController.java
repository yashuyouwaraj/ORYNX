package com.orynx.execution.runtime;

import com.orynx.execution.outbox.ExecutionAdminJwtVerifier;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Authenticated read-only endpoint exposing registered execution runtime descriptors.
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
}
