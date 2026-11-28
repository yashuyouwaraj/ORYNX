package com.orynx.execution.config;

import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.observability.ExecutionMetrics;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Step 35: Declarative Kafka topic provisioning and startup topology verification
 * for the multi-instance execution plane.
 *
 * <p>Preserves all established topic contracts while explicitly defining multi-partition
 * execution topics (keyed by workflowId) and dead-letter topics (.DLT).
 */
@Configuration
@EnableConfigurationProperties(ExecutionKafkaTopicProperties.class)
@Slf4j
public class ExecutionKafkaTopologyConfig {

    public static final String TOPIC_WORKFLOW_EXECUTION = "workflow-execution";
    public static final String TOPIC_WORKFLOW_CANCELLED = "workflow-cancelled";
    public static final String TOPIC_WORKFLOW_PAUSED = "workflow-paused";
    public static final String TOPIC_WORKFLOW_RESUMED = "workflow-resumed";
    public static final String DLT_SUFFIX = ".DLT";

    public static final List<String> EXECUTION_TOPICS = List.of(
            TOPIC_WORKFLOW_EXECUTION,
            ExecutionEventProducer.TOPIC_TASK_STARTED,
            ExecutionEventProducer.TOPIC_TASK_COMPLETED,
            ExecutionEventProducer.TOPIC_WORKFLOW_COMPLETED,
            ExecutionEventProducer.TOPIC_WORKFLOW_EXECUTION_PAUSED
    );

    public static final List<String> CONTROL_TOPICS = List.of(
            TOPIC_WORKFLOW_CANCELLED,
            TOPIC_WORKFLOW_PAUSED,
            TOPIC_WORKFLOW_RESUMED
    );

    @Bean
    public SmartInitializingSingleton executionRebalanceListenerRegistrar(
            ObjectProvider<ConcurrentKafkaListenerContainerFactory<?, ?>> factoryProvider,
            ExecutionConsumerRebalanceListener rebalanceListener
    ) {
        return () -> {
            ConcurrentKafkaListenerContainerFactory<?, ?> factory = factoryProvider.getIfAvailable();
            if (factory != null && factory.getContainerProperties().getConsumerRebalanceListener() == null) {
                factory.getContainerProperties().setConsumerRebalanceListener(rebalanceListener);
                log.info("Registered ExecutionConsumerRebalanceListener on Kafka listener container factory");
            }
        };
    }

    @Bean
    public SmartInitializingSingleton executionKafkaAdminConfigurer(
            ObjectProvider<KafkaAdmin> kafkaAdminProvider,
            ExecutionKafkaTopicProperties props
    ) {
        return () -> {
            KafkaAdmin admin = kafkaAdminProvider.getIfAvailable();
            if (admin != null) {
                int timeoutSec = (int) Math.max(1L, props.getTopics().getVerifyTimeoutMs() / 1000L);
                admin.setOperationTimeout(timeoutSec);
                admin.setCloseTimeout(timeoutSec);
                admin.setFatalIfBrokerNotAvailable(props.getTopics().isFailFast());
            }
        };
    }

    @Bean
    @ConditionalOnExpression(
            "${orynx.execution.kafka.topics.provisioning-enabled:true} and ${spring.kafka.listener.auto-startup:true}"
    )
    public KafkaAdmin.NewTopics executionPlaneTopics(ExecutionKafkaTopicProperties props) {
        List<NewTopic> topics = buildDeclaredTopics(props);
        return new KafkaAdmin.NewTopics(topics.toArray(NewTopic[]::new));
    }

    public List<NewTopic> buildDeclaredTopics(ExecutionKafkaTopicProperties props) {
        props.validate();
        int execPartitions = props.getTopics().getExecutionPartitions();
        int ctrlPartitions = props.getTopics().getControlPartitions();
        int dltPartitions = props.getTopics().getDltPartitions();
        short rf = props.getTopics().getReplicationFactor();

        List<NewTopic> topics = new ArrayList<>();
        for (String name : EXECUTION_TOPICS) {
            topics.add(TopicBuilder.name(name).partitions(execPartitions).replicas(rf).build());
            topics.add(TopicBuilder.name(name + DLT_SUFFIX).partitions(dltPartitions).replicas(rf).build());
        }
        for (String name : CONTROL_TOPICS) {
            topics.add(TopicBuilder.name(name).partitions(ctrlPartitions).replicas(rf).build());
            topics.add(TopicBuilder.name(name + DLT_SUFFIX).partitions(dltPartitions).replicas(rf).build());
        }

        log.info("Declared {} execution-plane Kafka topics (executionPartitions={}, controlPartitions={}, dltPartitions={}, replicationFactor={})",
                topics.size(), execPartitions, ctrlPartitions, dltPartitions, rf);
        return topics;
    }

    @Bean
    @ConditionalOnExpression(
            "${orynx.execution.kafka.topics.provisioning-enabled:true} and ${spring.kafka.listener.auto-startup:true}"
    )
    public ApplicationRunner executionKafkaTopologyVerifier(
            ObjectProvider<KafkaAdmin> kafkaAdminProvider,
            ExecutionKafkaTopicProperties props,
            ObjectProvider<ExecutionMetrics> metricsProvider
    ) {
        return args -> verifyTopology(
                kafkaAdminProvider.getIfAvailable(),
                props,
                metricsProvider.getIfAvailable()
        );
    }

    public static void verifyTopology(
            KafkaAdmin kafkaAdmin,
            ExecutionKafkaTopicProperties props,
            ExecutionMetrics metrics
    ) {
        if (kafkaAdmin == null) {
            log.debug("KafkaAdmin bean unavailable; skipping startup Kafka topology verification.");
            return;
        }
        long timeoutMs = Math.max(1000L, props.getTopics().getVerifyTimeoutMs());
        Map<String, Object> adminProps = new HashMap<>(kafkaAdmin.getConfigurationProperties());
        adminProps.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) timeoutMs);
        adminProps.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) timeoutMs);
        adminProps.put(AdminClientConfig.RETRIES_CONFIG, 0);
        try (AdminClient admin = AdminClient.create(adminProps)) {
            Map<String, TopicDescription> descriptions = admin
                    .describeTopics(Set.of(TOPIC_WORKFLOW_EXECUTION))
                    .allTopicNames()
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
            TopicDescription execTopic = descriptions.get(TOPIC_WORKFLOW_EXECUTION);
            if (execTopic == null) {
                handleFailure("Required Kafka topic '" + TOPIC_WORKFLOW_EXECUTION + "' was not found after provisioning",
                        props, metrics, null);
                return;
            }
            int actualPartitions = execTopic.partitions().size();
            int configuredConcurrency = props.getConsumer().getConcurrency();
            if (actualPartitions < configuredConcurrency) {
                log.warn("Kafka topic '{}' has {} partition(s), which is less than configured listener concurrency ({}). "
                                + "Excess consumer threads will remain idle until partitions are increased.",
                        TOPIC_WORKFLOW_EXECUTION, actualPartitions, configuredConcurrency);
                if (metrics != null) {
                    metrics.recordKafkaTopologyWarning("concurrency_exceeds_partitions");
                }
            } else {
                log.info("Verified Kafka execution topology: topic='{}', partitions={}, listenerConcurrency={}, groupId='{}'",
                        TOPIC_WORKFLOW_EXECUTION, actualPartitions, configuredConcurrency, props.getConsumer().getGroupId());
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            handleFailure("Interrupted while verifying Kafka execution topology", props, metrics, ie);
        } catch (Exception ex) {
            handleFailure("Kafka execution topology verification failed: " + ex.getMessage(), props, metrics, ex);
        }
    }

    private static void handleFailure(
            String message,
            ExecutionKafkaTopicProperties props,
            ExecutionMetrics metrics,
            Throwable cause
    ) {
        if (metrics != null) {
            metrics.recordKafkaTopologyWarning("provisioning_failed");
        }
        if (props.getTopics().isFailFast()) {
            log.error("{} (fail-fast enabled; aborting startup)", message, cause);
            throw new IllegalStateException(message, cause);
        }
        log.error("{} (fail-fast disabled; continuing startup and retrying via Kafka listener)", message);
    }
}
