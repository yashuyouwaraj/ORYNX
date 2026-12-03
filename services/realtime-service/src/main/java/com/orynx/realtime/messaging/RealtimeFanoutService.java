package com.orynx.realtime.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.realtime.event.RealtimeDispatchEnvelope;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Fans out realtime events to STOMP subscribers across all replicas via Redis Pub/Sub
 * when enabled, or directly to the local STOMP broker in single-instance / test mode.
 */
@Service
@Slf4j
public class RealtimeFanoutService {

    private static final Pattern ALLOWED_TOPIC_PATTERN =
            Pattern.compile("^/topic/workflows/\\d+(?:/tasks|/agent-messages)?$");
    private static final Set<String> ALLOWED_USER_QUEUES = Set.of(
            "/queue/workflows",
            "/queue/tasks",
            "/queue/agent-messages"
    );

    private final SimpMessagingTemplate messagingTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final boolean redisFanoutEnabled;
    private final String fanoutChannel;

    @Autowired
    public RealtimeFanoutService(
            SimpMessagingTemplate messagingTemplate,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.realtime.redis-fanout.enabled:true}") boolean redisFanoutEnabled,
            @Value("${orynx.realtime.redis-fanout.channel:orynx:realtime:fanout}") String fanoutChannel
    ) {
        this.messagingTemplate = messagingTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.redisFanoutEnabled = redisFanoutEnabled;
        this.fanoutChannel = (fanoutChannel != null && !fanoutChannel.isBlank())
                ? fanoutChannel.trim()
                : "orynx:realtime:fanout";
    }

    public void dispatch(RealtimeDispatchEnvelope envelope) {
        if (envelope == null || envelope.getPayload() == null) {
            return;
        }
        if (redisFanoutEnabled && redisTemplate != null) {
            try {
                String serialized = objectMapper.writeValueAsString(envelope);
                redisTemplate.convertAndSend(fanoutChannel, serialized);
                recordDispatch("redis_pub");
                return;
            } catch (JsonProcessingException ex) {
                log.error("Failed to serialize realtime fan-out envelope: {}", ex.getMessage());
                recordDispatch("serialization_error");
                return;
            } catch (RuntimeException ex) {
                log.warn("Redis Pub/Sub fan-out failed on channel={}; falling back to local STOMP delivery: {}",
                        fanoutChannel, ex.getMessage());
                recordDispatch("redis_fallback_local");
            }
        }
        deliverLocally(envelope);
    }

    public void handleFanoutMessage(String rawEnvelopeJson) {
        if (rawEnvelopeJson == null || rawEnvelopeJson.isBlank()) {
            return;
        }
        try {
            RealtimeDispatchEnvelope envelope = objectMapper.readValue(rawEnvelopeJson, RealtimeDispatchEnvelope.class);
            deliverLocally(envelope);
        } catch (Exception ex) {
            log.warn("Ignoring malformed Redis fan-out message: {}", ex.getMessage());
            recordDispatch("malformed_fanout");
        }
    }

    public void deliverLocally(RealtimeDispatchEnvelope envelope) {
        if (envelope == null || envelope.getPayload() == null) {
            return;
        }
        boolean delivered = false;
        String topic = envelope.getTopicDestination();
        if (topic != null && !topic.isBlank()) {
            if (ALLOWED_TOPIC_PATTERN.matcher(topic).matches()) {
                messagingTemplate.convertAndSend(topic, envelope.getPayload());
                delivered = true;
            } else {
                log.warn("Rejected unauthorized realtime fan-out topic destination: {}", topic);
                recordDispatch("rejected_destination");
            }
        }
        String userQueue = envelope.getUserQueueDestination();
        if (envelope.getUserId() != null && userQueue != null && !userQueue.isBlank()) {
            if (ALLOWED_USER_QUEUES.contains(userQueue)) {
                messagingTemplate.convertAndSendToUser(
                        String.valueOf(envelope.getUserId()),
                        userQueue,
                        envelope.getPayload()
                );
                delivered = true;
            } else {
                log.warn("Rejected unauthorized realtime fan-out user queue destination: {}", userQueue);
                recordDispatch("rejected_destination");
            }
        }
        if (delivered) {
            recordDispatch("local_stomp");
        }
    }

    private void recordDispatch(String mode) {
        if (meterRegistry != null) {
            Counter.builder("orynx.realtime.events.dispatched")
                    .tag("service", "realtime-service")
                    .tag("mode", mode)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
