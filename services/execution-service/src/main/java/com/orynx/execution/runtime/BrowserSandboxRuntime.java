package com.orynx.execution.runtime;

import com.orynx.execution.http.SsrfProtectionValidator;
import com.orynx.execution.http.SsrfViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Browser (Playwright) runtime contract and security gate.
 * Reuses SsrfProtectionValidator for DNS/IP/localhost/private/metadata protection.
 * Remains CONTRACT_ONLY / disabled until isolated Playwright container runner is verified.
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class BrowserSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "browser-playwright-contract";
    private static final Set<String> SENSITIVE_ACTIONS = Set.of(
            "click_submit", "submit_form", "fill_payment", "post_form", "download_auth", "purchase", "delete_remote"
    );

    private final RuntimeProperties properties;
    private final SsrfProtectionValidator ssrfValidator;

    @Autowired
    public BrowserSandboxRuntime(RuntimeProperties properties, SsrfProtectionValidator ssrfValidator) {
        this.properties = properties != null ? properties : new RuntimeProperties();
        this.ssrfValidator = ssrfValidator;
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.BrowserProperties b = properties.getBrowser();
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.BROWSER,
                "1.0-contract",
                RuntimeStatus.CONTRACT_ONLY,
                false,
                false,
                Set.of(RuntimeCapability.BROWSER_AUTOMATION, RuntimeCapability.NETWORK_EGRESS, RuntimeCapability.ARTIFACT_EMISSION),
                "Playwright browser runtime contract with SSRF/domain/HITL enforcement (isolated runner deferred)",
                b.getTimeoutMs(),
                b.getMaxMemoryMb(),
                true
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.BROWSER;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = Map.of("runtimeId", RUNTIME_ID, "runtimeType", RuntimeType.BROWSER.name());

        RuntimeFailureCategory policyFailure = validatePolicy(request);
        if (policyFailure != null) {
            String msg = policyFailure == RuntimeFailureCategory.HITL_REQUIRED
                    ? "Sensitive browser action '" + request.action() + "' requires HITL approval"
                    : "Browser navigation blocked by security policy";
            return RuntimeExecutionResult.failed(
                    policyFailure, msg, "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }

        return RuntimeExecutionResult.failed(
                RuntimeFailureCategory.RUNTIME_DISABLED,
                "Browser runtime is CONTRACT_ONLY until isolated Playwright container runner is verified",
                "", "", null, System.currentTimeMillis() - start, false, audit
        );
    }

    /**
     * Publicly testable policy check: SSRF, DNS/IP, domain allowlist, navigation cap, HITL mutation gate.
     */
    public RuntimeFailureCategory validatePolicy(RuntimeExecutionRequest request) {
        if (request == null) {
            return RuntimeFailureCategory.INVALID_INPUT;
        }
        RuntimeProperties.BrowserProperties b = properties.getBrowser();
        String action = request.action().toLowerCase(Locale.ROOT);
        boolean approved = Boolean.TRUE.equals(request.payload().get("hitlApproved"));
        if (b.isRequireHitlForMutations() && SENSITIVE_ACTIONS.contains(action) && !approved) {
            return RuntimeFailureCategory.HITL_REQUIRED;
        }

        Object rawUrl = request.payload().get("url");
        if (rawUrl instanceof String url && !url.isBlank()) {
            try {
                SsrfProtectionValidator.ValidatedTarget target = ssrfValidator.validateUrl(url);
                Set<String> allowedDomains = RuntimeProperties.parseCsv(b.getAllowedDomains(), true);
                if (allowedDomains.isEmpty() || !isDomainAllowed(target.originalHost(), allowedDomains)) {
                    return RuntimeFailureCategory.POLICY_DENIED;
                }
            } catch (SsrfViolationException ex) {
                return RuntimeFailureCategory.SSRF_BLOCKED;
            }
        }

        Object rawSteps = request.payload().get("steps");
        if (rawSteps instanceof Collection<?> steps && steps.size() > b.getMaxNavigations()) {
            return RuntimeFailureCategory.RESOURCE_LIMIT;
        }
        return null;
    }

    public static boolean isDomainAllowed(String host, Set<String> allowedDomains) {
        if (host == null || host.isBlank() || allowedDomains == null || allowedDomains.isEmpty()) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        for (String allowed : allowedDomains) {
            if (normalized.equals(allowed) || normalized.endsWith("." + allowed)) {
                return true;
            }
        }
        return false;
    }
}
