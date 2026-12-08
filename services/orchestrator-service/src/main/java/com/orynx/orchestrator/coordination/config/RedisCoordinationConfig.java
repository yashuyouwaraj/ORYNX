package com.orynx.orchestrator.coordination.config;

import io.lettuce.core.resource.DnsResolvers;
import io.lettuce.core.resource.SocketAddressResolver;
import io.lettuce.core.resource.Transports;
import io.netty.channel.socket.SocketChannel;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.resolver.dns.NoopDnsCache;
import io.netty.resolver.dns.NoopDnsCnameCache;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

@Configuration
public class RedisCoordinationConfig {

    /**
     * Leave Redis hostnames unresolved and disable Netty's DNS/CNAME caches so Lettuce
     * re-resolves container DNS immediately on reconnect instead of pinning a stale container IP.
     */
    @Bean
    public ClientResourcesBuilderCustomizer lettuceDynamicDnsCustomizer() {
        return builder -> builder
                .socketAddressResolver(SocketAddressResolver.create(DnsResolvers.UNRESOLVED))
                .addressResolverGroup(new DnsAddressResolverGroup(
                        new DnsNameResolverBuilder()
                                .channelType(Transports.datagramChannelClass())
                                .socketChannelType(Transports.socketChannelClass().asSubclass(SocketChannel.class))
                                .resolveCache(NoopDnsCache.INSTANCE)
                                .cnameCache(NoopDnsCnameCache.INSTANCE)
                ));
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }

    @Bean
    @SuppressWarnings("unchecked")
    public RedisScript<List> admitWorkflowScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/admit_workflow.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean
    @SuppressWarnings("unchecked")
    public RedisScript<List> releaseWorkflowScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/release_workflow.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean
    public RedisScript<Long> releaseLockScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/release_lock.lua"));
        script.setResultType(Long.class);
        return script;
    }
}
