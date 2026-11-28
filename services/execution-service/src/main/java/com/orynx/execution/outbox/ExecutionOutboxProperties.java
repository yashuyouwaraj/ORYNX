package com.orynx.execution.outbox;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Step 33B: Configuration properties for execution-service transactional outbox,
 * relay concurrency/lease budgets, retry backoff, and retention cleanup.
 */
@Component
@ConfigurationProperties(prefix = "orynx.execution.outbox")
@Getter
@Setter
public class ExecutionOutboxProperties {

    private boolean writeEnabled = true;
    private boolean relayEnabled = true;

    private Relay relay = new Relay();
    private Cleanup cleanup = new Cleanup();

    @Getter
    @Setter
    public static class Relay {
        private int batchSize = 10;
        private long sendTimeoutMs = 3000L;
        private long leaseDurationSeconds = 60L;
        private long leaseSafetyMarginSeconds = 5L;
        private long pollIntervalMs = 1000L;
        private int maxBatchesPerTick = 5;
        private int maxAttempts = 10;
        private long initialBackoffMs = 1000L;
        private long maxBackoffMs = 60000L;
        private double backoffMultiplier = 2.0;
    }

    @Getter
    @Setter
    public static class Cleanup {
        private boolean enabled = true;
        private int retentionDays = 7;
        private int batchSize = 500;
        private long intervalMs = 3600000L;
    }
}
