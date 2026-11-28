package com.orynx.execution.config;

import com.orynx.execution.observability.ExecutionMetrics;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Step 35: Observes Kafka consumer group partition assignments, revocations, and lost partitions
 * across execution-service instances.
 *
 * <p>Does NOT blindly acknowledge in-flight records during rebalance; database leases and
 * generation fencing remain the authoritative correctness barrier.
 */
@Component
@Slf4j
public class ExecutionConsumerRebalanceListener implements ConsumerAwareRebalanceListener {

    private final ExecutionInstanceIdentity instanceIdentity;
    private final ExecutionMetrics executionMetrics;
    private final ConcurrentHashMap<String, Set<Integer>> assignedPartitionsByTopic = new ConcurrentHashMap<>();

    @Autowired
    public ExecutionConsumerRebalanceListener(
            ExecutionInstanceIdentity instanceIdentity,
            @Autowired(required = false) ExecutionMetrics executionMetrics
    ) {
        this.instanceIdentity = instanceIdentity;
        this.executionMetrics = executionMetrics;
        // AUD35-002: Pre-register consumed topic gauges at 0 so ExecutionNoPartitionsAssigned fires
        // even when a newly started instance is starved and receives an empty assignment.
        if (executionMetrics != null) {
            executionMetrics.updateAssignedPartitions(ExecutionKafkaTopologyConfig.TOPIC_WORKFLOW_EXECUTION, 0);
            for (String ctrlTopic : ExecutionKafkaTopologyConfig.CONTROL_TOPICS) {
                executionMetrics.updateAssignedPartitions(ctrlTopic, 0);
            }
        }
    }

    @Override
    public void onPartitionsAssigned(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        Map<String, Set<Integer>> byTopic = groupByTopic(partitions);
        for (Map.Entry<String, Set<Integer>> entry : byTopic.entrySet()) {
            String topic = entry.getKey();
            Set<Integer> topicSet = assignedPartitionsByTopic.computeIfAbsent(topic, k -> ConcurrentHashMap.newKeySet());
            topicSet.addAll(entry.getValue());
            updateGauge(topic, topicSet.size());
        }
        if (executionMetrics != null) {
            executionMetrics.recordKafkaRebalance("assigned");
        }
        log.info("Kafka partitions ASSIGNED on instance={}: groupId={}, assigned={}, totalByTopic={}",
                instanceIdentity.getInstanceId(),
                safeGroupId(consumer),
                formatPartitions(partitions),
                snapshotCounts());
    }

    @Override
    public void onPartitionsRevokedBeforeCommit(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        removePartitions(partitions, "revoked");
        log.warn("Kafka partitions REVOKED on instance={}: groupId={}, revoked={}, remainingByTopic={}",
                instanceIdentity.getInstanceId(),
                safeGroupId(consumer),
                formatPartitions(partitions),
                snapshotCounts());
    }

    @Override
    public void onPartitionsLost(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
        removePartitions(partitions, "lost");
        log.error("Kafka partitions LOST on instance={}: groupId={}, lost={}, remainingByTopic={}",
                instanceIdentity.getInstanceId(),
                safeGroupId(consumer),
                formatPartitions(partitions),
                snapshotCounts());
    }

    public Set<Integer> getAssignedPartitions(String topic) {
        Set<Integer> set = assignedPartitionsByTopic.get(topic);
        return set == null ? Set.of() : Collections.unmodifiableSet(new HashSet<>(set));
    }

    public int getTotalAssignedPartitions() {
        return assignedPartitionsByTopic.values().stream().mapToInt(Set::size).sum();
    }

    private void removePartitions(Collection<TopicPartition> partitions, String eventTag) {
        Map<String, Set<Integer>> byTopic = groupByTopic(partitions);
        for (Map.Entry<String, Set<Integer>> entry : byTopic.entrySet()) {
            String topic = entry.getKey();
            Set<Integer> topicSet = assignedPartitionsByTopic.get(topic);
            if (topicSet != null) {
                topicSet.removeAll(entry.getValue());
                updateGauge(topic, topicSet.size());
            }
        }
        if (executionMetrics != null) {
            executionMetrics.recordKafkaRebalance(eventTag);
        }
    }

    private void updateGauge(String topic, int count) {
        if (executionMetrics != null) {
            executionMetrics.updateAssignedPartitions(topic, count);
        }
    }

    private Map<String, Set<Integer>> groupByTopic(Collection<TopicPartition> partitions) {
        Map<String, Set<Integer>> byTopic = new HashMap<>();
        if (partitions != null) {
            for (TopicPartition tp : partitions) {
                byTopic.computeIfAbsent(tp.topic(), k -> new HashSet<>()).add(tp.partition());
            }
        }
        return byTopic;
    }

    private String safeGroupId(Consumer<?, ?> consumer) {
        try {
            return consumer != null && consumer.groupMetadata() != null
                    ? consumer.groupMetadata().groupId()
                    : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private String formatPartitions(Collection<TopicPartition> partitions) {
        if (partitions == null || partitions.isEmpty()) {
            return "[]";
        }
        return partitions.stream()
                .map(tp -> tp.topic() + "-" + tp.partition())
                .sorted()
                .collect(Collectors.joining(",", "[", "]"));
    }

    private Map<String, Integer> snapshotCounts() {
        Map<String, Integer> counts = new HashMap<>();
        assignedPartitionsByTopic.forEach((k, v) -> counts.put(k, v.size()));
        return counts;
    }
}
