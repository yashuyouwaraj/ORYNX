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
        private boolean requireHitlForMutations = true;
    }

    @Data
    public static class DockerProperties {
        private boolean enabled = false;
        private String allowedImages = "";
        private long timeoutMs = 30_000L;
        private int maxMemoryMb = 256;
        private double maxCpuCores = 0.5;
        private int maxPids = 32;
        private int maxOutputBytes = 65_536;
        private boolean allowHostSocket = false;
    }

    @Data
    public static class TerminalProperties {
        private boolean enabled = false;
        private String allowedCommands = "echo,pwd,ls,cat,head,tail,wc,sort,uniq,grep,jq";
        private long timeoutMs = 10_000L;
        private int maxMemoryMb = 128;
        private int maxOutputBytes = 32_768;
        private int maxPids = 16;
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
