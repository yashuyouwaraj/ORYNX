package com.orynx.execution.config;

import io.lettuce.core.RedisURI;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;

import java.net.InetSocketAddress;
import java.net.SocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutionRedisDynamicDnsConfigTest {

    @Test
    void lettuceDynamicDnsCustomizerKeepsHostnameUnresolvedForReconnectResolution() {
        ExecutionRedisConfig config = new ExecutionRedisConfig();
        ClientResourcesBuilderCustomizer customizer = config.lettuceDynamicDnsCustomizer();

        DefaultClientResources.Builder builder = DefaultClientResources.builder();
        customizer.customize(builder);
        ClientResources resources = builder.build();
        try {
            SocketAddress resolved = resources.socketAddressResolver().resolve(RedisURI.create("redis", 6379));
            assertThat(resolved).isInstanceOf(InetSocketAddress.class);
            InetSocketAddress inet = (InetSocketAddress) resolved;
            assertThat(inet.isUnresolved()).isTrue();
            assertThat(inet.getHostString()).isEqualTo("redis");
            assertThat(inet.getPort()).isEqualTo(6379);
        } finally {
            resources.shutdown();
        }
    }
}
