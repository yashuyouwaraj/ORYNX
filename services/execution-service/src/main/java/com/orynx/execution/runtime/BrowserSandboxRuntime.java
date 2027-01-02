package com.orynx.execution.runtime;

import com.orynx.execution.http.SsrfProtectionValidator;
import com.orynx.execution.http.SsrfViolationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Browser (Playwright) runtime contract and security gate.
 * Reuses SsrfProtectionValidator for DNS/IP/localhost/private/metadata/redirect protection,
 * enforces internal Docker hostname & port allowlists, navigation caps, and HITL mutation gates.
 * Remains CONTRACT_ONLY / disabled until an isolated Playwright container image is available and verified.
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class BrowserSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "browser-playwright-contract";
    private static final Pattern IP_LITERAL_HOST = Pattern.compile(
            "^(\\d+\\.\\d+\\.\\d+\\.\\d+|\\d+|0x[0-9a-fA-F]+|\\[?[0-9a-fA-F:]+\\]?)$"
    );
    private static final Set<String> SENSITIVE_ACTIONS = Set.of(
            "click_submit", "submit_form", "submit", "fill_payment", "post_form",
            "download_auth", "purchase", "transfer", "login", "delete", "delete_remote"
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
                "Playwright browser runtime contract with SSRF/redirect/internal-host/HITL enforcement (image unavailable locally)",
                b.getTimeoutMs(),
                b.getMaxMemoryMb(),
                true,
                "CONTRACT_ONLY",
                null
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.BROWSER;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = DockerCliSupport.buildAudit(RUNTIME_ID, RuntimeType.BROWSER, request);

        if (DockerCliSupport.hasOrgMismatch(request)) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.POLICY_DENIED,
                    "Organization mismatch between request payload and authenticated context",
                    "", "", null, System.currentTimeMillis() - start, false, audit
            );
        }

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
                "Browser runtime is CONTRACT_ONLY until isolated Playwright container runner is available and verified",
                "", "", null, System.currentTimeMillis() - start, false, audit
        );
    }

    /**
     * Publicly testable policy check: SSRF, DNS/IP, IP-literals, internal Docker hostnames,
     * port allowlist, redirect chain validation, domain allowlist, navigation cap, and HITL gate.
     */
    public RuntimeFailureCategory validatePolicy(RuntimeExecutionRequest request) {
        if (request == null) {
            return RuntimeFailureCategory.INVALID_INPUT;
        }
        if (DockerCliSupport.hasOrgMismatch(request)) {
            return RuntimeFailureCategory.POLICY_DENIED;
        }
        RuntimeProperties.BrowserProperties b = properties.getBrowser();
        String action = request.action().toLowerCase(Locale.ROOT);
        boolean approved = Boolean.TRUE.equals(request.payload().get("hitlApproved"));
        if (b.isRequireHitlForMutations() && SENSITIVE_ACTIONS.contains(action) && !approved) {
            return RuntimeFailureCategory.HITL_REQUIRED;
        }

        Set<String> allowedDomains = RuntimeProperties.parseCsv(b.getAllowedDomains(), true);
        Set<String> blockedHosts = RuntimeProperties.parseCsv(b.getBlockedHostnames(), true);
        Set<String> allowedPorts = RuntimeProperties.parseCsv(b.getAllowedPorts(), false);

        URI currentUri = null;
        Object rawUrl = request.payload().get("url");
        if (rawUrl instanceof String url && !url.isBlank()) {
            RuntimeFailureCategory urlCheck = validateSingleUrl(url, null, allowedDomains, blockedHosts, allowedPorts);
            if (urlCheck != null) {
                return urlCheck;
            }
            try {
                currentUri = URI.create(url.trim()).normalize();
            } catch (IllegalArgumentException ignored) {
                return RuntimeFailureCategory.SSRF_BLOCKED;
            }
        }

        Object rawRedirects = request.payload().get("redirectUrls");
        if (rawRedirects instanceof Collection<?> redirects) {
            if (redirects.size() > b.getMaxRedirects()) {
                return RuntimeFailureCategory.RESOURCE_LIMIT;
            }
            for (Object item : redirects) {
                if (item instanceof String rUrl && !rUrl.isBlank()) {
                    RuntimeFailureCategory rCheck = validateSingleUrl(rUrl, currentUri, allowedDomains, blockedHosts, allowedPorts);
                    if (rCheck != null) {
                        return rCheck;
                    }
                    try {
                        currentUri = currentUri != null ? currentUri.resolve(rUrl.trim()).normalize() : URI.create(rUrl.trim()).normalize();
                    } catch (IllegalArgumentException ignored) {
                        return RuntimeFailureCategory.SSRF_BLOCKED;
                    }
                }
            }
        }

        Object rawSteps = request.payload().get("steps");
        if (rawSteps instanceof Collection<?> steps && steps.size() > b.getMaxNavigations()) {
            return RuntimeFailureCategory.RESOURCE_LIMIT;
        }
        return null;
    }

    private RuntimeFailureCategory validateSingleUrl(
            String rawUrl,
            URI baseUri,
            Set<String> allowedDomains,
            Set<String> blockedHosts,
            Set<String> allowedPorts
    ) {
        try {
            SsrfProtectionValidator.ValidatedTarget target = baseUri != null
                    ? ssrfValidator.validateRedirect(baseUri, rawUrl)
                    : ssrfValidator.validateUrl(rawUrl);
            String host = target.originalHost() == null ? "" : target.originalHost().trim().toLowerCase(Locale.ROOT);
            if (host.isEmpty() || blockedHosts.contains(host) || IP_LITERAL_HOST.matcher(host).matches()) {
                return RuntimeFailureCategory.SSRF_BLOCKED;
            }
            if (!allowedPorts.isEmpty() && !allowedPorts.contains(String.valueOf(target.port()))) {
                return RuntimeFailureCategory.POLICY_DENIED;
            }
            if (allowedDomains.isEmpty() || !isDomainAllowed(host, allowedDomains)) {
                return RuntimeFailureCategory.POLICY_DENIED;
            }
            return null;
        } catch (SsrfViolationException ex) {
            return RuntimeFailureCategory.SSRF_BLOCKED;
        }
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
