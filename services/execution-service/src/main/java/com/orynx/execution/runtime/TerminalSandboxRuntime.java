package com.orynx.execution.runtime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Terminal sandbox runtime contract.
 * Enforces strict command allowlist, blocks shell metacharacters and path traversal,
 * and never executes directly on the host shell. Remains CONTRACT_ONLY until isolated runner is verified.
 */
@Component
@EnableConfigurationProperties(RuntimeProperties.class)
public class TerminalSandboxRuntime implements ExecutionRuntime {

    public static final String RUNTIME_ID = "terminal-sandbox-contract";
    private static final Pattern SHELL_META = Pattern.compile("[;|&`$><\\r\\n]");
    private static final Pattern PATH_TRAVERSAL = Pattern.compile("(^|[\\s/\\\\])\\.\\.([\\s/\\\\]|$)");

    private final RuntimeProperties properties;

    @Autowired
    public TerminalSandboxRuntime(RuntimeProperties properties) {
        this.properties = properties != null ? properties : new RuntimeProperties();
    }

    @Override
    public RuntimeDescriptor descriptor() {
        RuntimeProperties.TerminalProperties t = properties.getTerminal();
        return new RuntimeDescriptor(
                RUNTIME_ID,
                RuntimeType.TERMINAL,
                "1.0-contract",
                RuntimeStatus.CONTRACT_ONLY,
                false,
                false,
                Set.of(RuntimeCapability.COMMAND_EXECUTION),
                "Allowlisted isolated terminal runtime contract (never executes on host shell)",
                t.getTimeoutMs(),
                t.getMaxMemoryMb(),
                true
        );
    }

    @Override
    public boolean supports(RuntimeExecutionRequest request) {
        return request != null && request.runtimeType() == RuntimeType.TERMINAL;
    }

    @Override
    public RuntimeExecutionResult execute(RuntimeExecutionRequest request) {
        long start = System.currentTimeMillis();
        Map<String, Object> audit = Map.of("runtimeId", RUNTIME_ID, "runtimeType", RuntimeType.TERMINAL.name());
        String violation = validatePolicy(request);
        if (violation != null) {
            return RuntimeExecutionResult.failed(
                    RuntimeFailureCategory.POLICY_DENIED, violation, "", "", null,
                    System.currentTimeMillis() - start, false, audit
            );
        }
        return RuntimeExecutionResult.failed(
                RuntimeFailureCategory.RUNTIME_DISABLED,
                "Terminal runtime is CONTRACT_ONLY until isolated container runner is verified",
                "", "", null, System.currentTimeMillis() - start, false, audit
        );
    }

    public String validatePolicy(RuntimeExecutionRequest request) {
        if (request == null) {
            return "Request must not be null";
        }
        Object rawCmd = request.payload().get("command");
        if (!(rawCmd instanceof String cmd) || cmd.isBlank()) {
            return "payload.command must be a non-empty string";
        }
        String trimmed = cmd.trim();
        if (SHELL_META.matcher(trimmed).find()) {
            return "Shell metacharacters are prohibited in terminal commands";
        }
        if (PATH_TRAVERSAL.matcher(trimmed).find()) {
            return "Path traversal sequences are prohibited in terminal commands";
        }
        Object workDir = request.payload().get("workingDir");
        if (workDir instanceof String wd && !wd.isBlank()) {
            String nwd = wd.trim().replace('\\', '/');
            if (!nwd.equals("/tmp/work") && !nwd.startsWith("/tmp/work/")) {
                return "workingDir must reside inside /tmp/work";
            }
            if (PATH_TRAVERSAL.matcher(nwd).find()) {
                return "Path traversal prohibited in workingDir";
            }
        }
        String[] parts = trimmed.split("\\s+");
        String base = parts[0].toLowerCase(Locale.ROOT);
        if (base.contains("/") || base.contains("\\")) {
            return "Absolute or relative executable paths are prohibited";
        }
        Set<String> allowed = RuntimeProperties.parseCsv(properties.getTerminal().getAllowedCommands(), true);
        if (!allowed.contains(base)) {
            return "Command '" + base + "' is not in the configured allowlist";
        }
        return null;
    }
}
