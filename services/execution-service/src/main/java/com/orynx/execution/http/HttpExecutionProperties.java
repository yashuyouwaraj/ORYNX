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
}
