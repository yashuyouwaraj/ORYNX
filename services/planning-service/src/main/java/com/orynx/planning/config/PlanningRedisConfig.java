package com.orynx.planning.config;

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

@Configuration
public class PlanningRedisConfig {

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
}
