package com.orynx.execution.runtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Security-first runtime configuration. All execution runtimes default to DISABLED.
 */
@Data
@ConfigurationProperties(prefix = "orynx.execution.runtime")
public class RuntimeProperties {

    private boolean enabled = false;
    private PythonProperties python = new PythonProperties();
    private BrowserProperties browser = new BrowserProperties();
    private DockerProperties docker = new DockerProperties();
    private TerminalProperties terminal = new TerminalProperties();

    @Data
    public static class PythonProperties {
        private boolean enabled = false;
        private String mode = "docker";
        private String image = "orynx/sandbox-runner:py312";
        private String dockerBinary = "docker";
        private String pullPolicy = "never";
        private String runnerMountPath = "";
        private long timeoutMs = 15_000L;
        private int maxMemoryMb = 256;
        private double maxCpuCores = 0.5;
        private int maxPids = 32;
        private int maxOutputBytes = 65_536;
        private boolean networkEnabled = false;
        private boolean isolationVerified = false;
        private String allowedImports = "json,math,re,datetime,collections,itertools,statistics,csv,decimal,fractions";
    }

    @Data
    public static class BrowserProperties {
        private boolean enabled = false;
        private String image = "orynx/sandbox-runner:browser";
        private long timeoutMs = 20_000L;
        private int maxMemoryMb = 512;
        private int maxNavigations = 5;
        private int maxRedirects = 3;
        private int maxOutputBytes = 65_536;
        private String allowedDomains = "";
        private String allowedPorts = "80,443";
        private String blockedHostnames = "localhost,postgres,redis,kafka,zookeeper,auth-service,orchestrator-service,execution-service,memory-service,gateway-service,planning-service,realtime-service,local-embedding-service,qdrant,neo4j,minio";
        private boolean requireHitlForMutations = true;
    }

    @Data
    public static class DockerProperties {
        private boolean enabled = false;
        private String dockerBinary = "docker";
        private String pullPolicy = "never";
        private String allowedImages = "";
        private long timeoutMs = 30_000L;
        private int maxMemoryMb = 256;
        private double maxCpuCores = 0.5;
        private int maxPids = 32;
        private int maxOutputBytes = 65_536;
        private boolean allowHostSocket = false;
        private boolean isolationVerified = false;
    }

    @Data
    public static class TerminalProperties {
        private boolean enabled = false;
        private String dockerBinary = "docker";
        private String pullPolicy = "never";
        private String image = "alpine:3.17";
        private String allowedCommands = "echo,pwd,ls,cat,head,tail,wc,sort,uniq,grep,jq";
        private long timeoutMs = 10_000L;
        private int maxMemoryMb = 128;
        private double maxCpuCores = 0.25;
        private int maxOutputBytes = 32_768;
        private int maxPids = 16;
        private boolean isolationVerified = false;
    }

    public static Set<String> parseCsv(String raw, boolean lowercase) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> lowercase ? s.toLowerCase(Locale.ROOT) : s)
                .forEach(result::add);
        return Collections.unmodifiableSet(result);
    }
}
