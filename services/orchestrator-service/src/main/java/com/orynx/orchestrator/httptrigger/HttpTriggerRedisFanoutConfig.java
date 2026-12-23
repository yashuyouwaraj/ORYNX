package com.orynx.orchestrator.httptrigger;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

/**
 * Subscribes each orchestrator-service replica to the shared Redis Pub/Sub channel
 * for synchronous HTTP trigger completion notifications.
 */
@Configuration
@ConditionalOnProperty(name = "orynx.http-triggers.redis-fanout.enabled", havingValue = "true", matchIfMissing = true)
public class HttpTriggerRedisFanoutConfig {

    @Bean
    public ChannelTopic httpTriggerCompletionTopic(
            @Value("${orynx.http-triggers.redis-fanout.channel:" + HttpTriggerExecutionWaiter.DEFAULT_CHANNEL + "}") String channel
    ) {
        return new ChannelTopic(channel);
    }

    @Bean
    public MessageListenerAdapter httpTriggerCompletionListenerAdapter(HttpTriggerExecutionWaiter waiter) {
        return new MessageListenerAdapter(waiter, "onRemoteCompletionMessage");
    }

    @Bean
    public RedisMessageListenerContainer httpTriggerRedisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            MessageListenerAdapter httpTriggerCompletionListenerAdapter,
            ChannelTopic httpTriggerCompletionTopic
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(httpTriggerCompletionListenerAdapter, httpTriggerCompletionTopic);
        return container;
    }
}
