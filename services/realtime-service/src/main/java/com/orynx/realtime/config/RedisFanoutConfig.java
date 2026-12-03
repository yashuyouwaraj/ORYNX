package com.orynx.realtime.config;

import com.orynx.realtime.messaging.RealtimeFanoutService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

/**
 * Subscribes each realtime-service replica to the shared Redis Pub/Sub fan-out channel
 * so STOMP clients connected to any replica receive Kafka events consumed by any other replica.
 */
@Configuration
@ConditionalOnProperty(name = "orynx.realtime.redis-fanout.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(RedisConnectionFactory.class)
public class RedisFanoutConfig {

    @Bean
    public ChannelTopic realtimeFanoutTopic(
            @Value("${orynx.realtime.redis-fanout.channel:orynx:realtime:fanout}") String channel
    ) {
        return new ChannelTopic(channel);
    }

    @Bean
    public MessageListenerAdapter realtimeFanoutListenerAdapter(RealtimeFanoutService fanoutService) {
        return new MessageListenerAdapter(fanoutService, "handleFanoutMessage");
    }

    @Bean
    public RedisMessageListenerContainer realtimeRedisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            MessageListenerAdapter realtimeFanoutListenerAdapter,
            ChannelTopic realtimeFanoutTopic
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(realtimeFanoutListenerAdapter, realtimeFanoutTopic);
        return container;
    }
}
