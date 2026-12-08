package com.orynx.orchestrator.coordination;

import com.orynx.orchestrator.coordination.config.RedisCoordinationConfig;
import io.lettuce.core.RedisURI;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.NoopDnsCache;
import io.netty.resolver.dns.NoopDnsCnameCache;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.net.SocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class RedisDynamicDnsConfigTest {

    @Test
    void lettuceDynamicDnsCustomizerKeepsHostnameUnresolvedForReconnectResolution() {
        RedisCoordinationConfig config = new RedisCoordinationConfig();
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

            assertThat(resources.addressResolverGroup())
                    .isInstanceOf(DnsAddressResolverGroup.class)
                    .isNotSameAs(DefaultClientResources.DEFAULT_ADDRESS_RESOLVER_GROUP);
            Object dnsBuilder = ReflectionTestUtils.getField(resources.addressResolverGroup(), "dnsResolverBuilder");
            assertThat(ReflectionTestUtils.getField(dnsBuilder, "resolveCache")).isSameAs(NoopDnsCache.INSTANCE);
            assertThat(ReflectionTestUtils.getField(dnsBuilder, "cnameCache")).isSameAs(NoopDnsCnameCache.INSTANCE);
        } finally {
            resources.shutdown();
        }
    }
}
