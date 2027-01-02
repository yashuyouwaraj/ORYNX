package com.orynx.orchestrator.capability;

import com.orynx.orchestrator.capability.dto.CapabilityResponse;
import com.orynx.orchestrator.capability.dto.DeprecateCapabilityRequest;
import com.orynx.orchestrator.capability.dto.RegisterCapabilityRequest;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/capabilities")
@RequiredArgsConstructor
public class CapabilityController {

    private final CapabilityService capabilityService;
    private final CapabilityResolverService resolverService;
    private final OrchestratorJwtService jwtService;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CapabilityResponse registerCapability(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @Valid @RequestBody RegisterCapabilityRequest request
    ) {
        OrchestratorJwtService.AdminPrincipal principal = jwtService.requireAdminPrincipal(authorizationHeader);
        return capabilityService.registerCapability(request, principal.userId());
    }

    @GetMapping
    public Page<CapabilityResponse> listCapabilities(
            @RequestParam(value = "status", required = false) CapabilityStatus status,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "q", required = false) String query,
            Pageable pageable
    ) {
        return capabilityService.listCapabilities(status, category, query, pageable);
    }

    @GetMapping("/{capabilityKey}")
    public CapabilityResponse getLatestActiveCapability(@PathVariable String capabilityKey) {
        return capabilityService.getLatestActiveCapability(capabilityKey);
    }

    @GetMapping("/{capabilityKey}/versions/{version}")
    public CapabilityResponse getCapabilityVersion(
            @PathVariable String capabilityKey,
            @PathVariable String version
    ) {
        return capabilityService.getCapabilityVersion(capabilityKey, version);
    }

    @PostMapping("/{capabilityKey}/versions/{version}/deprecate")
    public CapabilityResponse deprecateCapability(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @PathVariable String capabilityKey,
            @PathVariable String version,
            @Valid @RequestBody DeprecateCapabilityRequest request
    ) {
        jwtService.requireAdminPrincipal(authorizationHeader);
        return capabilityService.deprecateCapability(capabilityKey, version, request);
    }

    @PostMapping("/resolve")
    public CapabilityResolverService.CapabilityResolutionResponse resolveCapability(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @RequestBody CapabilityResolverService.ResolveCapabilityRequest request
    ) {
        return resolverService.resolve(request, authorizationHeader);
    }

    @GetMapping("/compatibility")
    public java.util.List<CapabilityResolverService.CompatibilityEntry> getCompatibility(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        return resolverService.getCompatibilityMatrix(authorizationHeader);
    }

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    public CapabilitySkillEntity registerSkill(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader,
            @RequestBody CapabilityResolverService.RegisterSkillRequest request
    ) {
        jwtService.requireAdminPrincipal(authorizationHeader);
        return resolverService.registerSkill(request);
    }

    @GetMapping("/skills")
    public java.util.List<CapabilitySkillEntity> listSkills() {
        return resolverService.listActiveSkills();
    }
}
