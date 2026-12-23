package com.orynx.realtime.config;

import com.orynx.realtime.messaging.RealtimeFanoutService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RedisFanoutConfigRegistrationTest {

    @Configuration
    static class StubConfig {
        @Bean
        RealtimeFanoutService realtimeFanoutService() {
            return mock(RealtimeFanoutService.class);
        }

        @Bean
        RedisConnectionFactory redisConnectionFactory() {
            return mock(RedisConnectionFactory.class);
        }
    }

    @Test
    void registersRedisListenerContainerWhenFanoutEnabledByDefault() {
        RedisFanoutConfig cfg = new RedisFanoutConfig();
        RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
        var topic = cfg.realtimeFanoutTopic("orynx:realtime:fanout");
        var adapter = cfg.realtimeFanoutListenerAdapter(mock(RealtimeFanoutService.class));
        RedisMessageListenerContainer container = cfg.realtimeRedisMessageListenerContainer(factory, adapter, topic);

        assertThat(RedisFanoutConfig.class.isAnnotationPresent(ConditionalOnBean.class)).isFalse();
        assertThat(topic.getTopic()).isEqualTo("orynx:realtime:fanout");
        assertThat(container.getConnectionFactory()).isSameAs(factory);
        assertThat(container.isAutoStartup()).isTrue();
    }

    @Test
    void skipsRedisListenerContainerWhenFanoutDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(RedisFanoutConfig.class, StubConfig.class)
                .withPropertyValues("orynx.realtime.redis-fanout.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(RedisMessageListenerContainer.class));
    }
}
