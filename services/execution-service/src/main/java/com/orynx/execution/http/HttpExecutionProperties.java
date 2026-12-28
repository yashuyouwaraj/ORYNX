package com.orynx.execution.http;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "orynx.execution.http")
@Getter
@Setter
public class HttpExecutionProperties {

    private int connectTimeoutMs = 5_000;

    private int readTimeoutMs = 10_000;

    private int maxResponseBytes = 32_768;

    private int maxRedirects = 3;

    private String allowedHosts = "";

    private String blockedHosts = "";

    /**
     * Comma-separated allowed destination TCP ports (1..65535).
     * Defaults to "80,443" in docker/development; production/staging profiles default to "443".
     */
    private String allowedPorts = "80,443";

    /**
     * When true (forced on in prod/staging profiles), an empty allowedHosts list fails closed
     * instead of allowing unrestricted public egress.
     */
    private boolean failClosedEmptyAllowlist = false;

    /** WS-4D: Maximum concurrent outbound HTTP_CALL requests per normalized destination host. */
    private int perHostMaxConcurrent = 8;

    /** WS-4D: Bounded wait timeout (ms) when acquiring a per-host bulkhead permit. */
    private long bulkheadAcquireTimeoutMs = 1_000L;

    /** WS-4D/4E: Maximum number of normalized hosts retained in bulkhead/breaker registries. */
    private int maxTrackedHosts = 256;

    /** WS-4D: Idle TTL (ms) before an inactive host entry becomes eligible for eviction. */
    private long hostEntryIdleTtlMs = 300_000L;

    /** WS-4E: Consecutive eligible availability failures before opening a host circuit breaker. */
    private int circuitBreakerFailureThreshold = 5;

    /** WS-4E: Duration (ms) a tripped host circuit breaker remains OPEN before HALF_OPEN probing. */
    private long circuitBreakerOpenDurationMs = 30_000L;

    /** WS-4E: Number of concurrent probes permitted in HALF_OPEN state. */
    private int circuitBreakerHalfOpenProbes = 1;

    /** WS-4C: Conservative default — do not auto-retry unknown post-dispatch GET/HEAD/OPTIONS unless opted in. */
    private boolean retryUnknownOnSafeMethods = false;

    /** WS-3R: Enforce orchestrator-side HTTP governance before dispatch (forced on in prod/staging profiles). */
    private boolean governanceEnabled = false;

    /** WS-3R: Timeout (ms) for internal governance authorization RPC to orchestrator-service. */
    private int governanceTimeoutMs = 5_000;
}
