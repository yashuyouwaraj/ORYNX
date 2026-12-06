package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.ExecutionRequestProducer;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.kafka.WorkflowCancellationProducer;
import com.orynx.orchestrator.kafka.WorkflowPauseProducer;
import com.orynx.orchestrator.kafka.WorkflowResumeProducer;
import com.orynx.orchestrator.outbox.OutboxWriter;
import com.orynx.orchestrator.workflow.WorkflowEventPublisher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkflowMemorySnapshotDispatchTest {

    @Mock
    private WorkflowRepository workflowRepository;
    @Mock
    private KafkaProducer kafkaProducer;
    @Mock
    private WorkflowEventPublisher workflowEventPublisher;
    @Mock
    private WorkflowTaskRepository workflowTaskRepository;
    @Mock
    private WorkflowExecutionEngine workflowExecutionEngine;
    @Mock
    private ExecutionRequestProducer executionRequestProducer;
    @Mock
    private WorkflowExecutionRepository workflowExecutionRepository;
    @Mock
    private WorkflowCancellationProducer workflowCancellationProducer;
    @Mock
    private WorkflowPauseProducer workflowPauseProducer;
    @Mock
    private WorkflowResumeProducer workflowResumeProducer;
    @Mock
    private OrganizationalMemoryService organizationalMemoryService;
    @Mock
    private MemoryServiceClient memoryServiceClient;
    @Mock
    private OutboxWriter outboxWriter;

    private WorkflowService workflowService;
    private Method dispatchMethod;

    @BeforeEach
    void setUp() throws Exception {
        workflowService = new WorkflowService(
                workflowRepository,
                kafkaProducer,
                workflowEventPublisher,
                workflowTaskRepository,
                workflowExecutionEngine,
                executionRequestProducer,
                workflowExecutionRepository,
                workflowCancellationProducer,
                workflowPauseProducer,
                workflowResumeProducer
        );
        setField("organizationalMemoryService", organizationalMemoryService);
        setField("memoryServiceClient", memoryServiceClient);
        setField("outboxWriter", outboxWriter);

        dispatchMethod = WorkflowService.class.getDeclaredMethod(
                "dispatchExecutionRequest", WorkflowExecutionRequestEvent.class
        );
        dispatchMethod.setAccessible(true);
    }

    private void setField(String name, Object value) throws Exception {
        Field f = WorkflowService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(workflowService, value);
    }

    private void invokeDispatch(WorkflowExecutionRequestEvent event) throws Throwable {
        try {
            dispatchMethod.invoke(workflowService, event);
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }

    private WorkflowExecutionRequestEvent baseEvent() {
        return WorkflowExecutionRequestEvent.builder()
                .eventId("evt-1")
                .workflowId(20L)
                .executionId(30L)
                .userId(10L)
                .generation(1L)
                .tasks(List.of(
                        TaskExecutionRequest.builder().agentKey("planner").build(),
                        TaskExecutionRequest.builder().agentKey("planner").build(),
                        TaskExecutionRequest.builder().agentKey(" ").build(),
                        TaskExecutionRequest.builder().agentKey("reviewer").build()
                ))
                .build();
    }

    @Test
    void disabledMemoryServiceClientFallsBackToLocalOrganizationalMemoryService() throws Throwable {
        when(memoryServiceClient.isEnabled()).thenReturn(false);
        when(organizationalMemoryService.buildExecutionMemoryBundle(10L, 20L, 30L, List.of("planner", "reviewer")))
                .thenReturn(new OrganizationalMemoryService.ExecutionMemoryBundle(
                        Map.of("env", "local"),
                        Map.of("planner", Map.of("mode", "fast"))
                ));
        when(outboxWriter.isWriteEnabled()).thenReturn(true);

        WorkflowExecutionRequestEvent event = baseEvent();
        invokeDispatch(event);

        verify(memoryServiceClient, never()).fetchExecutionMemoryBundle(any(), any(), any(), any());
        verify(organizationalMemoryService).buildExecutionMemoryBundle(10L, 20L, 30L, List.of("planner", "reviewer"));
        assertEquals(Map.of("env", "local"), event.getMemory());
        assertEquals(Map.of("planner", Map.of("mode", "fast")), event.getAgentMemories());
        verify(outboxWriter).enqueue(eq("evt-1"), eq(20L), eq("WorkflowExecutionRequestEvent"), anyString(), eq(event));
    }

    @Test
    void enabledMemoryServiceClientFetchesSnapshotAndEnqueuesEvent() throws Throwable {
        when(memoryServiceClient.isEnabled()).thenReturn(true);
        when(memoryServiceClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner", "reviewer")))
                .thenReturn(new OrganizationalMemoryService.ExecutionMemoryBundle(
                        Map.of("env", "remote"),
                        Map.of("reviewer", Map.of("strict", true))
                ));
        when(outboxWriter.isWriteEnabled()).thenReturn(false);

        WorkflowExecutionRequestEvent event = baseEvent();
        invokeDispatch(event);

        verify(organizationalMemoryService, never()).buildExecutionMemoryBundle(any(), any(), any(), any());
        assertEquals(Map.of("env", "remote"), event.getMemory());
        assertEquals(Map.of("reviewer", Map.of("strict", true)), event.getAgentMemories());
        verify(executionRequestProducer).publishExecutionRequest(event);
    }

    @Test
    void failClosedMemoryServiceErrorAbortsDispatchBeforeOutboxOrKafka() {
        when(memoryServiceClient.isEnabled()).thenReturn(true);
        when(memoryServiceClient.fetchExecutionMemoryBundle(10L, 20L, 30L, List.of("planner", "reviewer")))
                .thenThrow(new MemoryServiceUnavailableException("memory-service unavailable"));

        WorkflowExecutionRequestEvent event = baseEvent();
        assertThrows(MemoryServiceUnavailableException.class, () -> invokeDispatch(event));

        assertNull(event.getMemory());
        assertNull(event.getAgentMemories());
        verifyNoInteractions(outboxWriter);
        verifyNoInteractions(executionRequestProducer);
    }

    @Test
    void prePopulatedSnapshotIsPreservedWithoutDuplicateFetch() throws Throwable {
        when(outboxWriter.isWriteEnabled()).thenReturn(true);

        WorkflowExecutionRequestEvent event = WorkflowExecutionRequestEvent.builder()
                .eventId("evt-pre")
                .workflowId(20L)
                .executionId(30L)
                .userId(10L)
                .generation(2L)
                .memory(Map.of("pre", "value"))
                .agentMemories(Map.of("planner", Map.of("cached", true)))
                .build();

        invokeDispatch(event);

        verify(memoryServiceClient, never()).fetchExecutionMemoryBundle(any(), any(), any(), any());
        verifyNoInteractions(organizationalMemoryService);
        assertEquals(Map.of("pre", "value"), event.getMemory());
        verify(outboxWriter).enqueue(eq("evt-pre"), eq(20L), eq("WorkflowExecutionRequestEvent"), anyString(), eq(event));
    }

    @Test
    void dispatchPopulatesTenantScopedSafeAgentProfilesWithoutLeakingSecrets() throws Throwable {
        AgentRepository agentRepository = mock(AgentRepository.class);
        AgentService realAgentService = new AgentService(agentRepository, null, null, null, null, null);
        setField("agentService", realAgentService);

        when(memoryServiceClient.isEnabled()).thenReturn(false);
        when(organizationalMemoryService.buildExecutionMemoryBundle(10L, 20L, 30L, List.of("planner", "reviewer")))
                .thenReturn(new OrganizationalMemoryService.ExecutionMemoryBundle(Map.of(), Map.of()));
        when(outboxWriter.isWriteEnabled()).thenReturn(false);

        Agent planner = Agent.builder()
                .userId(10L)
                .agentKey("planner")
                .displayName("Planner Bot")
                .role("PLANNER")
                .metadataJson("{\"team\":\"core\",\"apiKey\":\"raw-secret\",\"nested\":{\"token\":\"abc\",\"region\":\"us-east\"}}")
                .build();
        when(agentRepository.findByUserIdAndAgentKeyIn(eq(10L), anyCollection()))
                .thenReturn(List.of(planner));

        WorkflowExecutionRequestEvent event = baseEvent();
        invokeDispatch(event);

        verify(agentRepository).findByUserIdAndAgentKeyIn(eq(10L), anyCollection());
        assertNotNull(event.getAgents());
        assertTrue(event.getAgents().containsKey("planner"));
        Map<String, Object> profile = event.getAgents().get("planner");
        assertEquals("planner", profile.get("agentKey"));
        assertEquals("Planner Bot", profile.get("displayName"));
        assertEquals("PLANNER", profile.get("role"));
        @SuppressWarnings("unchecked")
        Map<String, Object> safeMeta = (Map<String, Object>) profile.get("metadata");
        assertEquals("core", safeMeta.get("team"));
        assertFalse(safeMeta.containsKey("apiKey"));
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) safeMeta.get("nested");
        assertEquals("us-east", nested.get("region"));
        assertFalse(nested.containsKey("token"));
    }
}
