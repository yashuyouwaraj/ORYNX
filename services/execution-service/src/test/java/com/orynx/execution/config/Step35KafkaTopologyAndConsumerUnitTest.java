package com.orynx.execution.config;

import com.orynx.execution.observability.ExecutionMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Step35KafkaTopologyAndConsumerUnitTest {

    @Test
    void topicProperties_validateRejectsInvalidCountsAndBlankGroup() {
        ExecutionKafkaTopicProperties valid = new ExecutionKafkaTopicProperties();
        valid.validate();

        ExecutionKafkaTopicProperties zeroParts = new ExecutionKafkaTopicProperties();
        zeroParts.getTopics().setExecutionPartitions(0);
        assertThatThrownBy(zeroParts::validate).isInstanceOf(IllegalStateException.class);

        ExecutionKafkaTopicProperties zeroRf = new ExecutionKafkaTopicProperties();
        zeroRf.getTopics().setReplicationFactor((short) 0);
        assertThatThrownBy(zeroRf::validate).isInstanceOf(IllegalStateException.class);

        ExecutionKafkaTopicProperties zeroConc = new ExecutionKafkaTopicProperties();
        zeroConc.getConsumer().setConcurrency(0);
        assertThatThrownBy(zeroConc::validate).isInstanceOf(IllegalStateException.class);

        ExecutionKafkaTopicProperties blankGroup = new ExecutionKafkaTopicProperties();
        blankGroup.getConsumer().setGroupId("   ");
        assertThatThrownBy(blankGroup::validate).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void topologyConfig_declaresAll16ExecutionAndDltTopicsWithConfiguredPartitions() {
        ExecutionKafkaTopicProperties props = new ExecutionKafkaTopicProperties();
        props.getTopics().setExecutionPartitions(6);
        props.getTopics().setControlPartitions(4);
        props.getTopics().setDltPartitions(2);
        props.getTopics().setReplicationFactor((short) 1);

        ExecutionKafkaTopologyConfig config = new ExecutionKafkaTopologyConfig();
        List<NewTopic> declared = config.buildDeclaredTopics(props);
        assertThat(config.executionPlaneTopics(props)).isNotNull();

        assertThat(declared).hasSize(18);
        Map<String, NewTopic> byName = declared.stream()
                .collect(Collectors.toMap(NewTopic::name, t -> t));

        assertThat(byName.keySet()).contains(
                "workflow-execution", "workflow-execution.DLT",
                "workflow-cancelled", "workflow-cancelled.DLT",
                "workflow-paused", "workflow-paused.DLT",
                "workflow-resumed", "workflow-resumed.DLT",
                "task-started", "task-started.DLT",
                "task-completed", "task-completed.DLT",
                "workflow-completed", "workflow-completed.DLT",
                "workflow-execution-paused", "workflow-execution-paused.DLT",
                "agent-messages", "agent-messages.DLT"
        );
        assertThat(byName.get("workflow-execution").numPartitions()).isEqualTo(6);
        assertThat(byName.get("workflow-cancelled").numPartitions()).isEqualTo(4);
        assertThat(byName.get("workflow-execution.DLT").numPartitions()).isEqualTo(2);
        assertThat(byName.get("workflow-execution").replicationFactor()).isEqualTo((short) 1);
    }

    @Test
    void instanceIdentity_usesConfiguredSanitizedIdOrDeterministicFallback() {
        assertThat(ExecutionInstanceIdentity.resolve("execution-service-2")).isEqualTo("execution-service-2");
        assertThat(ExecutionInstanceIdentity.resolve("  exec node/1  ")).isEqualTo("exec-node-1");
        String fallback = ExecutionInstanceIdentity.resolve("");
        assertThat(fallback).isNotBlank().hasSizeLessThanOrEqualTo(64);
    }

    @Test
    void rebalanceListener_tracksAssignedPartitionsAndRecordsBoundedMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(registry);
        ExecutionInstanceIdentity identity = new ExecutionInstanceIdentity("exec-unit-1");
        ExecutionConsumerRebalanceListener listener = new ExecutionConsumerRebalanceListener(identity, metrics);

        // AUD35-002: Gauges pre-registered at 0 before any rebalance callback so partition-starvation alerts fire
        assertThat(registry.get("orynx.execution.kafka.assigned.partitions")
                .tag("topic", "workflow-execution").gauge().value()).isEqualTo(0.0);
        assertThat(registry.get("orynx.execution.kafka.assigned.partitions")
                .tag("topic", "workflow-cancelled").gauge().value()).isEqualTo(0.0);

        TopicPartition p0 = new TopicPartition("workflow-execution", 0);
        TopicPartition p1 = new TopicPartition("workflow-execution", 1);
        TopicPartition p2 = new TopicPartition("workflow-execution", 2);

        listener.onPartitionsAssigned(null, List.of(p0, p1, p2));
        assertThat(listener.getAssignedPartitions("workflow-execution")).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(registry.get("orynx.execution.kafka.assigned.partitions")
                .tag("topic", "workflow-execution").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("orynx.execution.kafka.rebalances")
                .tag("event", "assigned").counter().count()).isEqualTo(1.0);

        listener.onPartitionsRevokedBeforeCommit(null, List.of(p2));
        assertThat(listener.getAssignedPartitions("workflow-execution")).containsExactlyInAnyOrder(0, 1);
        assertThat(registry.get("orynx.execution.kafka.assigned.partitions")
                .tag("topic", "workflow-execution").gauge().value()).isEqualTo(2.0);
        assertThat(registry.get("orynx.execution.kafka.rebalances")
                .tag("event", "revoked").counter().count()).isEqualTo(1.0);

        listener.onPartitionsLost(null, List.of(p0, p1));
        assertThat(listener.getAssignedPartitions("workflow-execution")).isEmpty();
        assertThat(registry.get("orynx.execution.kafka.rebalances")
                .tag("event", "lost").counter().count()).isEqualTo(1.0);
    }

    @Test
    void topologyVerifier_respectsFailFastFlagWhenBrokerUnreachable() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ExecutionMetrics metrics = new ExecutionMetrics(registry);
        KafkaAdmin admin = mock(KafkaAdmin.class);
        when(admin.getConfigurationProperties()).thenReturn(Map.of("bootstrap.servers", "127.0.0.1:1"));

        ExecutionKafkaTopicProperties nonFailFast = new ExecutionKafkaTopicProperties();
        nonFailFast.getTopics().setVerifyTimeoutMs(1000L);
        nonFailFast.getTopics().setFailFast(false);
        ExecutionKafkaTopologyConfig.verifyTopology(admin, nonFailFast, metrics);
        assertThat(registry.get("orynx.execution.kafka.topology.warnings")
                .tag("reason", "provisioning_failed").counter().count()).isEqualTo(1.0);

        ExecutionKafkaTopicProperties failFast = new ExecutionKafkaTopicProperties();
        failFast.getTopics().setVerifyTimeoutMs(1000L);
        failFast.getTopics().setFailFast(true);
        assertThatThrownBy(() -> ExecutionKafkaTopologyConfig.verifyTopology(admin, failFast, metrics))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verification failed");
    }
}
