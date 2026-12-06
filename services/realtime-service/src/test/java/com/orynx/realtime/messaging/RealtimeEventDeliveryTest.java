package com.orynx.realtime.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.realtime.event.AgentMessageEvent;
import com.orynx.realtime.event.AgentMessagePayload;
import com.orynx.realtime.event.TaskExecutionEvent;
import com.orynx.realtime.event.WorkflowRealtimeEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RealtimeEventDeliveryTest {

    private SimpMessagingTemplate messagingTemplate;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        messagingTemplate = mock(SimpMessagingTemplate.class);
        objectMapper = new ObjectMapper();
    }

    @Test
    void workflowTaskAndAgentEventsDeliverToTenantScopedStompDestinationsWithoutLeakingUserId() throws Exception {
        RealtimeFanoutService fanoutService = new RealtimeFanoutService(
                messagingTemplate, null, objectMapper, null, false, "orynx:realtime:fanout"
        );
        RealtimeKafkaConsumer consumer = new RealtimeKafkaConsumer(fanoutService);

        // 1. Workflow event
        WorkflowRealtimeEvent wfEvent = WorkflowRealtimeEvent.builder()
                .workflowId(55L)
                .executionId(12L)
                .workflowName("Daily Sync")
                .status("RUNNING")
                .userId(99L)
                .build();
        consumer.consumeWorkflowEvent(wfEvent);

        ArgumentCaptor<Object> wfCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/55"), wfCaptor.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("99"), eq("/queue/workflows"), eq(wfEvent));
        assertFalse(objectMapper.writeValueAsString(wfCaptor.getValue()).contains("userId"));

        // 2. Task execution event
        TaskExecutionEvent taskEvent = TaskExecutionEvent.builder()
                .workflowId(55L)
                .executionId(12L)
                .taskId(300L)
                .taskName("fetch_orders")
                .status("COMPLETED")
                .userId(99L)
                .build();
        consumer.consumeTaskEvent(taskEvent);

        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/55/tasks"), eq(taskEvent));
        verify(messagingTemplate).convertAndSendToUser(eq("99"), eq("/queue/tasks"), eq(taskEvent));
        assertFalse(objectMapper.writeValueAsString(taskEvent).contains("userId"));

        // 3. Agent message handoff event (sanitized, userId omitted)
        AgentMessageEvent agentEvent = AgentMessageEvent.builder()
                .workflowId(55L)
                .executionId(12L)
                .userId(99L)
                .generation(2L)
                .fromAgentKey("planner\r\n")
                .toAgentKey("reviewer\t")
                .sourceTaskKey("plan")
                .targetTaskKey("review")
                .messageType("HANDOFF")
                .payloadJson("{\"summary\":\"ok\"}")
                .idempotencyKey("idem-1")
                .timestamp(1700000000000L)
                .build();
        consumer.consumeAgentMessage(agentEvent);

        ArgumentCaptor<Object> agentCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/55/agent-messages"), agentCaptor.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("99"), eq("/queue/agent-messages"), any(AgentMessagePayload.class));

        AgentMessagePayload delivered = assertInstanceOf(AgentMessagePayload.class, agentCaptor.getValue());
        assertEquals("planner", delivered.getFromAgentKey());
        assertEquals("reviewer", delivered.getToAgentKey());
        assertFalse(objectMapper.writeValueAsString(delivered).contains("userId"));
    }

    @Test
    void redisPubSubFanoutPublishesAndDeliversAcrossReplicasWithLocalFallbackOnRedisFailure() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RealtimeFanoutService fanoutService = new RealtimeFanoutService(
                messagingTemplate, redisTemplate, objectMapper, null, true, "orynx:realtime:fanout"
        );
        RealtimeKafkaConsumer consumer = new RealtimeKafkaConsumer(fanoutService);

        WorkflowRealtimeEvent event = WorkflowRealtimeEvent.builder()
                .workflowId(77L)
                .workflowName("Multi-Replica Test")
                .status("COMPLETED")
                .userId(8L)
                .build();

        consumer.consumeWorkflowEvent(event);

        ArgumentCaptor<String> redisPayloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate).convertAndSend(eq("orynx:realtime:fanout"), redisPayloadCaptor.capture());
        verifyNoInteractions(messagingTemplate);

        // Simulate replica receiving the Redis Pub/Sub message
        fanoutService.handleFanoutMessage(redisPayloadCaptor.getValue());
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/77"), any(Object.class));
        verify(messagingTemplate).convertAndSendToUser(eq("8"), eq("/queue/workflows"), any(Object.class));

        // Simulate Redis outage -> falls back to local STOMP delivery
        doThrow(new RuntimeException("Redis down")).when(redisTemplate).convertAndSend(anyString(), anyString());
        consumer.consumeWorkflowEvent(event);
        verify(messagingTemplate, times(2)).convertAndSend(eq("/topic/workflows/77"), any(Object.class));
    }

    @Test
    void malformedEventsAreSafelyIgnored() {
        RealtimeFanoutService fanoutService = new RealtimeFanoutService(
                messagingTemplate, null, objectMapper, null, false, "orynx:realtime:fanout"
        );
        RealtimeKafkaConsumer consumer = new RealtimeKafkaConsumer(fanoutService);

        consumer.consumeWorkflowEvent(null);
        consumer.consumeWorkflowEvent(new WorkflowRealtimeEvent());
        consumer.consumeTaskEvent(null);
        consumer.consumeTaskEvent(TaskExecutionEvent.builder().workflowId(1L).build());
        consumer.consumeAgentMessage(null);
        consumer.consumeAgentMessage(AgentMessageEvent.builder().workflowId(1L).build());
        fanoutService.handleFanoutMessage("not-valid-json");

        // Unauthorized destination injection via Redis Pub/Sub is rejected
        fanoutService.handleFanoutMessage(
                "{\"topicDestination\":\"/topic/workflows\",\"userId\":1,\"userQueueDestination\":\"/queue/admin\",\"payload\":{\"status\":\"OK\"}}"
        );

        verifyNoInteractions(messagingTemplate);
    }

    @Test
    void agentMessagePayloadRedactsSecretsAndDropsOversizedPayloadJson() {
        AgentMessageEvent withSecrets = AgentMessageEvent.builder()
                .workflowId(10L)
                .executionId(20L)
                .fromAgentKey("a1")
                .toAgentKey("a2")
                .payloadJson("{\"token\":\"Bearer eyJhbGciOiJSUzI1NiJ9.abc.def\",\"ref\":\"{{secret:API_KEY}}\"}")
                .build();

        AgentMessagePayload sanitized = AgentMessagePayload.fromEvent(withSecrets);
        assertNotNull(sanitized.getPayloadJson());
        assertFalse(sanitized.getPayloadJson().contains("eyJhbGciOiJSUzI1NiJ9"));
        assertFalse(sanitized.getPayloadJson().contains("{{secret:API_KEY}}"));
        assertTrue(sanitized.getPayloadJson().contains("Bearer [REDACTED]"));
        assertTrue(sanitized.getPayloadJson().contains("[REDACTED_SECRET]"));

        AgentMessageEvent oversized = AgentMessageEvent.builder()
                .workflowId(10L)
                .executionId(20L)
                .fromAgentKey("a1")
                .toAgentKey("a2")
                .payloadJson("{\"data\":\"" + "x".repeat(AgentMessagePayload.MAX_PAYLOAD_BYTES + 100) + "\"}")
                .build();
        assertNull(AgentMessagePayload.fromEvent(oversized).getPayloadJson());
    }

    @Test
    void structuredHandoffEnvelopePreservesMetadataAndRedactsSensitiveOutput() throws Exception {
        String envelopeJson = objectMapper.writeValueAsString(java.util.Map.ofEntries(
                java.util.Map.entry("schemaVersion", 1),
                java.util.Map.entry("fromAgentKey", "planner"),
                java.util.Map.entry("fromRole", "PLANNER"),
                java.util.Map.entry("toAgentKey", "reviewer"),
                java.util.Map.entry("toRole", "REVIEWER"),
                java.util.Map.entry("sourceTaskKey", "plan"),
                java.util.Map.entry("sourceTaskType", "ECHO"),
                java.util.Map.entry("targetTaskKey", "review"),
                java.util.Map.entry("targetTaskType", "HTTP_CALL"),
                java.util.Map.entry("selfHandoff", false),
                java.util.Map.entry("output", java.util.Map.of("summary", "ok", "auth", "Bearer secret-jwt-token"))
        ));
        AgentMessageEvent event = AgentMessageEvent.builder()
                .workflowId(10L)
                .executionId(20L)
                .fromAgentKey("planner")
                .toAgentKey("reviewer")
                .sourceTaskKey("plan")
                .targetTaskKey("review")
                .messageType("HANDOFF")
                .payloadJson(envelopeJson)
                .build();

        AgentMessagePayload payload = AgentMessagePayload.fromEvent(event);
        assertNotNull(payload.getPayloadJson());
        assertFalse(payload.getPayloadJson().contains("secret-jwt-token"));
        assertTrue(payload.getPayloadJson().contains("\"schemaVersion\":1"));
        assertTrue(payload.getPayloadJson().contains("\"fromRole\":\"PLANNER\""));
        assertTrue(payload.getPayloadJson().contains("\"selfHandoff\":false"));
    }

    @Test
    void kafkaWorkflowAndTaskContractsRouteByUserIdWithoutExposingUserIdInStompPayloads() throws Exception {
        RealtimeFanoutService fanoutService = new RealtimeFanoutService(
                messagingTemplate, null, objectMapper, null, false, "orynx:realtime:fanout"
        );
        RealtimeKafkaConsumer consumer = new RealtimeKafkaConsumer(fanoutService);

        // Simulate orchestrator Kafka JSON payloads carrying userId
        String wfKafkaJson = "{\"workflowId\":70,\"executionId\":700,\"workflowName\":\"Sync\",\"status\":\"COMPLETED\",\"generation\":2,\"timestamp\":1700000000000,\"eventId\":\"evt-wf-70\",\"userId\":333}";
        WorkflowRealtimeEvent wfEvent = objectMapper.readValue(wfKafkaJson, WorkflowRealtimeEvent.class);
        assertEquals(333L, wfEvent.getUserId());
        consumer.consumeWorkflowEvent(wfEvent);

        ArgumentCaptor<Object> wfCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/70"), wfCaptor.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("333"), eq("/queue/workflows"), any());
        String wfStompJson = objectMapper.writeValueAsString(wfCaptor.getValue());
        assertFalse(wfStompJson.contains("userId"));
        assertTrue(wfStompJson.contains("\"executionId\":700"));

        String taskKafkaJson = "{\"workflowId\":70,\"executionId\":700,\"taskId\":12,\"taskName\":\"fetch\",\"status\":\"COMPLETED\",\"generation\":2,\"eventId\":\"evt-task-12\",\"timestamp\":1700000000100,\"userId\":333}";
        TaskExecutionEvent taskEvent = objectMapper.readValue(taskKafkaJson, TaskExecutionEvent.class);
        assertEquals(333L, taskEvent.getUserId());
        consumer.consumeTaskEvent(taskEvent);

        ArgumentCaptor<Object> taskCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/70/tasks"), taskCaptor.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("333"), eq("/queue/tasks"), any());
        String taskStompJson = objectMapper.writeValueAsString(taskCaptor.getValue());
        assertFalse(taskStompJson.contains("userId"));
        assertTrue(taskStompJson.contains("\"executionId\":700"));
    }

    @Test
    void traceContextRecordInterceptorExtractsTraceparentAndMdcAndCleansUp() {
        com.orynx.realtime.config.KafkaConsumerConfig.TraceContextRecordInterceptor<String, String> interceptor =
                new com.orynx.realtime.config.KafkaConsumerConfig.TraceContextRecordInterceptor<>();
        org.apache.kafka.clients.consumer.ConsumerRecord<String, String> record =
                new org.apache.kafka.clients.consumer.ConsumerRecord<>("workflow-events", 0, 1L, "70", "{}");
        record.headers().add("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        record.headers().add("X-Correlation-ID", "corr-slice3b\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        record.headers().add("X-Workflow-ID", "70".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        try {
            interceptor.intercept(record, null);
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", org.slf4j.MDC.get("trace_id"));
            assertEquals("00f067aa0ba902b7", org.slf4j.MDC.get("span_id"));
            assertEquals("corr-slice3b", org.slf4j.MDC.get("correlationId"));
            assertEquals("70", org.slf4j.MDC.get("workflowId"));
        } finally {
            interceptor.afterRecord(record, null);
        }

        assertNull(org.slf4j.MDC.get("trace_id"));
        assertNull(org.slf4j.MDC.get("correlationId"));
        assertNull(org.slf4j.MDC.get("workflowId"));
    }
}
