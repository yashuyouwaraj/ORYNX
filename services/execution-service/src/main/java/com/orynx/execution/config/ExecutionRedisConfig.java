package com.orynx.execution.config;

import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.SocketAddressResolver;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ExecutionRedisConfig {

    /**
     * Leave Redis hostnames unresolved so Netty re-resolves container DNS on reconnect
     * instead of pinning a stale container IP after Redis restarts or recreations.
     */
    @Bean
    public ClientResourcesBuilderCustomizer lettuceDynamicDnsCustomizer() {
        return builder -> builder.socketAddressResolver(SocketAddressResolver.create(DnsResolvers.UNRESOLVED));
    }
}
