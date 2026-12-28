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
}
