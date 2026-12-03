package com.orynx.realtime.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Envelope published over Redis Pub/Sub so every horizontally-scaled realtime-service
 * replica delivers events to its locally connected STOMP sessions.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RealtimeDispatchEnvelope {

    private String topicDestination;
    private Long userId;
    private String userQueueDestination;
    private Object payload;
}
