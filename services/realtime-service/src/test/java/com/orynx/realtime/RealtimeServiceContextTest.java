package com.orynx.realtime;

import com.orynx.realtime.messaging.RealtimeFanoutService;
import com.orynx.realtime.messaging.RealtimeKafkaConsumer;
import com.orynx.realtime.security.WebSocketAuthChannelInterceptor;
import com.orynx.realtime.security.WebSocketOutboundAuthChannelInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "orynx.realtime.redis-fanout.enabled=false",
        "orynx.jwt.revocation.enabled=false"
})
class RealtimeServiceContextTest {

    @Autowired
    private RealtimeKafkaConsumer kafkaConsumer;

    @Autowired
    private RealtimeFanoutService fanoutService;

    @Autowired
    private WebSocketAuthChannelInterceptor inboundInterceptor;

    @Autowired
    private WebSocketOutboundAuthChannelInterceptor outboundInterceptor;

    @Test
    void contextLoadsWithRealtimeBeans() {
        assertNotNull(kafkaConsumer);
        assertNotNull(fanoutService);
        assertNotNull(inboundInterceptor);
        assertNotNull(outboundInterceptor);
    }
}
