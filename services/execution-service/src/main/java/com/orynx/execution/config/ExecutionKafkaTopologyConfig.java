package com.orynx.execution.config;

import com.orynx.execution.kafka.ExecutionEventProducer;
import com.orynx.execution.observability.ExecutionMetrics;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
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
    public static final String TOPIC_AGENT_MESSAGES = "agent-messages";
    public static final String DLT_SUFFIX = ".DLT";

    public static final List<String> EXECUTION_TOPICS = List.of(
            TOPIC_WORKFLOW_EXECUTION,
            ExecutionEventProducer.TOPIC_TASK_STARTED,
            ExecutionEventProducer.TOPIC_TASK_COMPLETED,
            ExecutionEventProducer.TOPIC_WORKFLOW_COMPLETED,
            ExecutionEventProducer.TOPIC_WORKFLOW_EXECUTION_PAUSED,
            TOPIC_AGENT_MESSAGES
    );

    public static final List<String> CONTROL_TOPICS = List.of(
            TOPIC_WORKFLOW_CANCELLED,
            TOPIC_WORKFLOW_PAUSED,
            TOPIC_WORKFLOW_RESUMED
    );

    /**
     * Configures KafkaAdmin timeouts/fail-fast AND attaches ExecutionConsumerRebalanceListener
     * to ConcurrentKafkaListenerContainerFactory during bean initialization — guaranteed to run
     * BEFORE KafkaAdmin.afterSingletonsInstantiated() and KafkaListenerAnnotationBeanPostProcessor
     * create listener containers (AUD35-001).
     */
    @Bean
    public static BeanPostProcessor executionKafkaTopologyBeanPostProcessor(
            ObjectProvider<ExecutionKafkaTopicProperties> propsProvider,
            ObjectProvider<ExecutionConsumerRebalanceListener> rebalanceListenerProvider
    ) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof KafkaAdmin admin) {
                    ExecutionKafkaTopicProperties props = propsProvider.getIfAvailable();
                    if (props != null) {
                        int timeoutSec = (int) Math.max(1L, props.getTopics().getVerifyTimeoutMs() / 1000L);
                        admin.setOperationTimeout(timeoutSec);
                        admin.setCloseTimeout(timeoutSec);
                        admin.setFatalIfBrokerNotAvailable(props.getTopics().isFailFast());
                        log.info("Configured KafkaAdmin (operationTimeout={}s, failFast={})",
                                timeoutSec, props.getTopics().isFailFast());
                    }
                } else if (bean instanceof ConcurrentKafkaListenerContainerFactory<?, ?> factory) {
                    ExecutionConsumerRebalanceListener rebalanceListener = rebalanceListenerProvider.getIfAvailable();
                    if (rebalanceListener != null
                            && factory.getContainerProperties().getConsumerRebalanceListener() == null) {
                        factory.getContainerProperties().setConsumerRebalanceListener(rebalanceListener);
                        log.info("Registered ExecutionConsumerRebalanceListener on Kafka listener container factory '{}'", beanName);
                    }
                }
                return bean;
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
        Set<String> requiredTopics = new LinkedHashSet<>(EXECUTION_TOPICS);
        requiredTopics.addAll(CONTROL_TOPICS);
        try (AdminClient admin = AdminClient.create(adminProps)) {
            Map<String, TopicDescription> descriptions = admin
                    .describeTopics(requiredTopics)
                    .allTopicNames()
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
            for (String required : requiredTopics) {
                if (descriptions.get(required) == null) {
                    handleFailure("Required Kafka topic '" + required + "' was not found after provisioning",
                            props, metrics, null);
                    return;
                }
            }
            int execPartitions = descriptions.get(TOPIC_WORKFLOW_EXECUTION).partitions().size();
            int configuredConcurrency = props.getConsumer().getConcurrency();
            if (execPartitions < configuredConcurrency) {
                log.warn("Kafka topic '{}' has {} partition(s), which is less than configured listener concurrency ({}). "
                                + "Excess consumer threads will remain idle until partitions are increased.",
                        TOPIC_WORKFLOW_EXECUTION, execPartitions, configuredConcurrency);
                if (metrics != null) {
                    metrics.recordKafkaTopologyWarning("concurrency_exceeds_partitions");
                }
            }
            int controlConcurrency = props.getConsumer().getControlConcurrency();
            for (String ctrlTopic : CONTROL_TOPICS) {
                int ctrlPartitions = descriptions.get(ctrlTopic).partitions().size();
                if (ctrlPartitions < controlConcurrency) {
                    log.warn("Kafka control topic '{}' has {} partition(s), which is less than configured control concurrency ({}).",
                            ctrlTopic, ctrlPartitions, controlConcurrency);
                    if (metrics != null) {
                        metrics.recordKafkaTopologyWarning("concurrency_exceeds_partitions");
                    }
                }
            }
            log.info("Verified Kafka execution topology: verifiedTopics={}, workflowExecutionPartitions={}, listenerConcurrency={}, controlConcurrency={}, groupId='{}'",
                    requiredTopics.size(), execPartitions, configuredConcurrency, controlConcurrency, props.getConsumer().getGroupId());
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
