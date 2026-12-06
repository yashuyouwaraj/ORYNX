package com.orynx.realtime.config;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.slf4j.MDC;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.converter.ConversionException;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Configures bounded consumer retries, poison-record skipping, and W3C traceparent /
 * correlation MDC propagation so realtime STOMP fan-out preserves trace context without
 * stalling partitions.
 */
@Configuration
@Slf4j
public class KafkaConsumerConfig {

    private static final TextMapGetter<Headers> KAFKA_HEADER_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Headers carrier) {
            List<String> keys = new ArrayList<>();
            if (carrier != null) {
                for (Header h : carrier) {
                    keys.add(h.key());
                }
            }
            return keys;
        }

        @Override
        public String get(Headers carrier, String key) {
            if (carrier == null || key == null) {
                return null;
            }
            Header header = carrier.lastHeader(key);
            return (header != null && header.value() != null)
                    ? new String(header.value(), StandardCharsets.UTF_8)
                    : null;
        }
    };

    @Bean
    public static BeanPostProcessor realtimeKafkaTracingBeanPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            @SuppressWarnings({"unchecked", "rawtypes"})
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof ConcurrentKafkaListenerContainerFactory factory) {
                    factory.setRecordInterceptor(new TraceContextRecordInterceptor<>());
                }
                return bean;
            }
        };
    }

    public static class TraceContextRecordInterceptor<K, V> implements RecordInterceptor<K, V> {
        private static final ThreadLocal<Scope> SCOPE_HOLDER = new ThreadLocal<>();
        private static final ThreadLocal<Map<String, String>> PREV_MDC_HOLDER = new ThreadLocal<>();

        @Override
        public ConsumerRecord<K, V> intercept(ConsumerRecord<K, V> record, Consumer<K, V> consumer) {
            if (record == null) {
                return null;
            }
            PREV_MDC_HOLDER.set(MDC.getCopyOfContextMap());
            Context extracted = W3CTraceContextPropagator.getInstance()
                    .extract(Context.current(), record.headers(), KAFKA_HEADER_GETTER);
            Scope scope = extracted.makeCurrent();
            SCOPE_HOLDER.set(scope);

            SpanContext spanContext = Span.fromContext(extracted).getSpanContext();
            if (spanContext.isValid()) {
                MDC.put("trace_id", spanContext.getTraceId());
                MDC.put("span_id", spanContext.getSpanId());
            }
            putHeaderMdc(record.headers(), "X-Correlation-ID", "correlationId");
            putHeaderMdc(record.headers(), "X-Workflow-ID", "workflowId");
            putHeaderMdc(record.headers(), "X-Execution-ID", "executionId");
            putHeaderMdc(record.headers(), "X-Event-ID", "eventId");
            return record;
        }

        @Override
        public void afterRecord(ConsumerRecord<K, V> record, Consumer<K, V> consumer) {
            Scope scope = SCOPE_HOLDER.get();
            if (scope != null) {
                scope.close();
                SCOPE_HOLDER.remove();
            }
            Map<String, String> prev = PREV_MDC_HOLDER.get();
            PREV_MDC_HOLDER.remove();
            if (prev == null || prev.isEmpty()) {
                MDC.clear();
            } else {
                MDC.setContextMap(prev);
            }
        }

        private static void putHeaderMdc(Headers headers, String headerName, String mdcKey) {
            if (headers == null) {
                return;
            }
            Header header = headers.lastHeader(headerName);
            if (header != null && header.value() != null) {
                String value = new String(header.value(), StandardCharsets.UTF_8)
                        .replaceAll("[\\r\\n\\t\\p{Cntrl}]", "")
                        .trim();
                if (!value.isEmpty()) {
                    MDC.put(mdcKey, value.length() > 128 ? value.substring(0, 128) : value);
                }
            }
        }
    }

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
