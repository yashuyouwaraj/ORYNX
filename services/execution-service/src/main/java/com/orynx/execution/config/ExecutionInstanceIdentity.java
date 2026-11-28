package com.orynx.execution.config;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.UUID;

/**
 * Step 35: Stable, container-safe execution-service instance identity used consistently
 * across lease coordination, heartbeats, recovery scanning, outbox relay, and Kafka rebalance logs.
 */
@Component
@Slf4j
public class ExecutionInstanceIdentity {

    private static final int MAX_INSTANCE_ID_LENGTH = 64;

    @Getter
    private final String instanceId;

    @Autowired
    public ExecutionInstanceIdentity(
            @Value("${orynx.execution.instance-id:}") String configuredInstanceId
    ) {
        this.instanceId = resolve(configuredInstanceId);
        log.info("Resolved execution-service instance identity: {}", this.instanceId);
    }

    public static String resolve(String configuredInstanceId) {
        if (configuredInstanceId != null && !configuredInstanceId.isBlank()) {
            String sanitized = sanitize(configuredInstanceId);
            if (!sanitized.isBlank()) {
                return sanitized;
            }
        }
        try {
            String host = sanitize(InetAddress.getLocalHost().getHostName());
            String prefix = host.isBlank() ? "exec" : host;
            String candidate = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
            return candidate.length() > MAX_INSTANCE_ID_LENGTH
                    ? candidate.substring(0, MAX_INSTANCE_ID_LENGTH)
                    : candidate;
        } catch (Exception e) {
            return "exec-" + UUID.randomUUID().toString().substring(0, 8);
        }
    }

    private static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        return cleaned.length() > MAX_INSTANCE_ID_LENGTH
                ? cleaned.substring(0, MAX_INSTANCE_ID_LENGTH)
                : cleaned;
    }
}
