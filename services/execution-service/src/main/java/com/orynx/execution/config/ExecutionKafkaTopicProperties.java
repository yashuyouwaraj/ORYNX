package com.orynx.execution.config;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Step 35: Declarative Kafka topic topology and multi-instance consumer configuration
 * for execution-service.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "orynx.execution.kafka")
public class ExecutionKafkaTopicProperties {

    private Topics topics = new Topics();
    private Consumer consumer = new Consumer();

    @PostConstruct
    public void validate() {
        if (topics.getExecutionPartitions() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.topics.execution-partitions must be >= 1");
        }
        if (topics.getControlPartitions() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.topics.control-partitions must be >= 1");
        }
        if (topics.getDltPartitions() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.topics.dlt-partitions must be >= 1");
        }
        if (topics.getReplicationFactor() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.topics.replication-factor must be >= 1");
        }
        if (consumer.getGroupId() == null || consumer.getGroupId().isBlank()) {
            throw new IllegalStateException("orynx.execution.kafka.consumer.group-id must not be blank");
        }
        if (consumer.getConcurrency() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.consumer.concurrency must be >= 1");
        }
        if (consumer.getControlConcurrency() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.consumer.control-concurrency must be >= 1");
        }
        if (consumer.getMaxPollRecords() < 1) {
            throw new IllegalStateException("orynx.execution.kafka.consumer.max-poll-records must be >= 1");
        }
        if (consumer.getMaxPollIntervalMs() < 1000) {
            throw new IllegalStateException("orynx.execution.kafka.consumer.max-poll-interval-ms must be >= 1000");
        }
    }

    @Getter
    @Setter
    public static class Topics {
        private boolean provisioningEnabled = true;
        private boolean failFast = false;
        private int executionPartitions = 6;
        private int controlPartitions = 6;
        private int dltPartitions = 3;
        private short replicationFactor = 1;
        private long verifyTimeoutMs = 5000L;
    }

    @Getter
    @Setter
    public static class Consumer {
        private String groupId = "execution-service";
        private int concurrency = 2;
        private int controlConcurrency = 1;
        private int maxPollRecords = 10;
        private int maxPollIntervalMs = 300000;
    }
}
