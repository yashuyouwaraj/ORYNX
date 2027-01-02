package com.orynx.execution.runtime;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Abstraction over subprocess invocation for isolated container runners.
 * Enables deterministic unit tests of command args, timeout, cancellation, and cleanup.
 */
public interface ProcessCommandExecutor {

    record ProcessResult(
            boolean timedOut,
            boolean cancelled,
            int exitCode,
            String stdout,
            String stderr
    ) {}

    ProcessResult execute(
            List<String> command,
            String stdinPayload,
            Map<String, String> environment,
            long timeoutMs,
            int maxOutputBytes,
            BooleanSupplier cancellationCheck,
            List<String> cleanupCommand
    );
}
