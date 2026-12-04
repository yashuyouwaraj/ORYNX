package com.orynx.memory.security;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Testcontainers(disabledWithoutDocker = true)
class MemoryRedisRevocationIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    @BeforeAll
    static void setUpRedis() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379));
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(2))
                .build();
        connectionFactory = new LettuceConnectionFactory(config, clientConfig);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
    }

    @AfterAll
    static void tearDownRedis() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void liveRedisEnforcesJtiUserValidAfterAndFailClosedOnOutage() {
        MemoryRedisRevocationService revocationService = new MemoryRedisRevocationService(
                redisTemplate, null, true, true, "orynx:auth:revoked:"
        );

        Instant now = Instant.now();
        assertEquals(MemoryRedisRevocationService.Status.VALID,
                revocationService.checkRevocation("jti-active", 42L, now));

        // 1. JTI revocation key
        String jtiKey = "orynx:auth:revoked:jti:" + MemoryRedisRevocationService.sha256Hex("jti-revoked");
        redisTemplate.opsForValue().set(jtiKey, "1");
        assertEquals(MemoryRedisRevocationService.Status.REVOKED,
                revocationService.checkRevocation("jti-revoked", 42L, now));

        // 2. User-level valid_after cutoff
        long cutoffMs = now.toEpochMilli();
        redisTemplate.opsForValue().set("orynx:auth:revoked:user:42:valid_after", String.valueOf(cutoffMs));
        assertEquals(MemoryRedisRevocationService.Status.REVOKED,
                revocationService.checkRevocation("jti-old", 42L, Instant.ofEpochMilli(cutoffMs - 1000)));
        assertEquals(MemoryRedisRevocationService.Status.VALID,
                revocationService.checkRevocation("jti-new", 42L, Instant.ofEpochMilli(cutoffMs + 1000)));

        // 3. Stop Redis -> fail-closed INFRA_UNAVAILABLE
        redis.stop();
        assertEquals(MemoryRedisRevocationService.Status.INFRA_UNAVAILABLE,
                revocationService.checkRevocation("jti-new", 42L, Instant.ofEpochMilli(cutoffMs + 1000)));
    }
}
