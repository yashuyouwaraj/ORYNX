package com.orynx.realtime.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.converter.ConversionException;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Configures bounded consumer retries and poison-record skipping so malformed
 * or unrecoverable Kafka records never stall realtime STOMP fan-out partitions.
 */
@Configuration
@Slf4j
public class KafkaConsumerConfig {

    @Bean
    public CommonErrorHandler kafkaCommonErrorHandler(
            @Value("${orynx.kafka.consumer.retry.interval-ms:500}") long retryIntervalMs,
            @Value("${orynx.kafka.consumer.retry.max-attempts:2}") long maxRetries
    ) {
        ConsumerRecordRecoverer recoverer = (record, exception) -> log.error(
                "Skipping unrecoverable realtime Kafka record: topic={}, partition={}, offset={}, cause={}",
                record != null ? record.topic() : "unknown",
                record != null ? record.partition() : -1,
                record != null ? record.offset() : -1L,
                exception != null ? exception.getMessage() : "unknown"
        );

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                recoverer,
                new FixedBackOff(Math.max(100L, retryIntervalMs), Math.max(0L, maxRetries))
        );
        errorHandler.addNotRetryableExceptions(
                DeserializationException.class,
                MessageConversionException.class,
                ConversionException.class
        );
        errorHandler.setCommitRecovered(true);
        return errorHandler;
    }
}
