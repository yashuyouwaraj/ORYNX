package com.orynx.execution.runtime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@Component
@Slf4j
public class DefaultProcessCommandExecutor implements ProcessCommandExecutor {

    @Override
    public ProcessResult execute(
            List<String> command,
            String stdinPayload,
            Map<String, String> environment,
            long timeoutMs,
            int maxOutputBytes,
            BooleanSupplier cancellationCheck,
            List<String> cleanupCommand
    ) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().clear();
        if (environment != null) {
            pb.environment().putAll(environment);
        }

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            return new ProcessResult(false, false, -1, "", "Failed to start runtime process: " + ex.getMessage());
        }

        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        int cap = maxOutputBytes > 0 ? maxOutputBytes : 65_536;

        Thread outReader = Thread.ofVirtual().start(() -> copyBounded(process.getInputStream(), stdoutBuf, cap));
        Thread errReader = Thread.ofVirtual().start(() -> copyBounded(process.getErrorStream(), stderrBuf, cap));

        if (stdinPayload != null) {
            try (OutputStream os = process.getOutputStream()) {
                os.write(stdinPayload.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {
                // Process may exit early on policy violation
            }
        } else {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
        }

        long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
        boolean timedOut = false;
        boolean cancelled = false;

        try {
            while (process.isAlive()) {
                if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
                    cancelled = true;
                    process.destroyForcibly();
                    runCleanup(cleanupCommand);
                    break;
                }
                if (System.currentTimeMillis() >= deadline) {
                    timedOut = true;
                    process.destroyForcibly();
                    runCleanup(cleanupCommand);
                    break;
                }
                if (process.waitFor(100, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cancelled = true;
            process.destroyForcibly();
            runCleanup(cleanupCommand);
        }

        try {
            outReader.join(1_000);
            errReader.join(1_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        int exitCode = process.isAlive() ? -1 : process.exitValue();
        return new ProcessResult(
                timedOut,
                cancelled,
                exitCode,
                stdoutBuf.toString(StandardCharsets.UTF_8),
                stderrBuf.toString(StandardCharsets.UTF_8)
        );
    }

    private static void copyBounded(InputStream in, ByteArrayOutputStream out, int maxBytes) {
        byte[] buf = new byte[4096];
        int total = 0;
        try (in) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (total < maxBytes) {
                    int writable = Math.min(n, maxBytes - total);
                    out.write(buf, 0, writable);
                    total += writable;
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void runCleanup(List<String> cleanupCommand) {
        if (cleanupCommand == null || cleanupCommand.isEmpty()) {
            return;
        }
        try {
            Process p = new ProcessBuilder(cleanupCommand).redirectErrorStream(true).start();
            p.waitFor(5, TimeUnit.SECONDS);
            p.destroyForcibly();
        } catch (Exception ex) {
            log.debug("Sandbox cleanup command failed: {}", ex.getMessage());
        }
    }
}
