package com.orynx.orchestrator.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.workflow.dto.WorkflowRealtimeEvent;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionEvent;
import com.orynx.orchestrator.workflow.task.TaskEventConsumer;
import com.orynx.orchestrator.workflow.task.TaskEventProducer;
import com.orynx.orchestrator.workflow.task.dto.TaskExecutionEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class WorkflowEventPublisherKafkaWiringTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void publishWorkflowAndTaskUpdatesDeferToAfterCommitAndPreserveUserIdInKafkaOnly() throws Exception {
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        WorkflowRepository workflowRepository = mock(WorkflowRepository.class);
        WorkflowEventProducer workflowEventProducer = mock(WorkflowEventProducer.class);
        TaskEventProducer taskEventProducer = mock(TaskEventProducer.class);

        WorkflowEventPublisher publisher = new WorkflowEventPublisher(messagingTemplate, workflowRepository);
        publisher.setWorkflowEventProducer(workflowEventProducer);
        publisher.setTaskEventProducer(taskEventProducer);
        publisher.setKafkaPublishExecutor(Runnable::run);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            publisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(42L)
                    .executionId(100L)
                    .workflowName("Nightly ETL")
                    .status("RUNNING")
                    .generation(2L)
                    .userId(77L)
                    .build());

            publisher.publishTaskUpdate(TaskExecutionEvent.builder()
                    .workflowId(42L)
                    .executionId(100L)
                    .taskId(9L)
                    .taskName("extract")
                    .status("RUNNING")
                    .generation(2L)
                    .build(), 77L);

            // Must not publish before commit
            verifyNoInteractions(messagingTemplate, workflowEventProducer, taskEventProducer);

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clear();
        }

        // Local STOMP never exposes userId
        ArgumentCaptor<Object> stompCaptor = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/42"), stompCaptor.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("77"), eq("/queue/workflows"), any());
        assertThat(objectMapper.writeValueAsString(stompCaptor.getValue())).doesNotContain("userId");

        // Kafka workflow-events carries userId for realtime routing
        ArgumentCaptor<WorkflowRealtimeEvent> wfKafkaCaptor = ArgumentCaptor.forClass(WorkflowRealtimeEvent.class);
        verify(workflowEventProducer).publishWorkflowEvent(wfKafkaCaptor.capture());
        JsonNode wfJson = objectMapper.readTree(objectMapper.writeValueAsString(wfKafkaCaptor.getValue()));
        assertThat(wfJson.get("workflowId").asLong()).isEqualTo(42L);
        assertThat(wfJson.get("executionId").asLong()).isEqualTo(100L);
        assertThat(wfJson.get("userId").asLong()).isEqualTo(77L);
        assertThat(wfJson.get("eventId").asText()).isNotBlank();

        // Kafka task-execution-events carries userId for realtime routing
        ArgumentCaptor<TaskExecutionEvent> taskKafkaCaptor = ArgumentCaptor.forClass(TaskExecutionEvent.class);
        verify(taskEventProducer).publishTaskEvent(taskKafkaCaptor.capture());
        JsonNode taskJson = objectMapper.readTree(objectMapper.writeValueAsString(taskKafkaCaptor.getValue()));
        assertThat(taskJson.get("workflowId").asLong()).isEqualTo(42L);
        assertThat(taskJson.get("executionId").asLong()).isEqualTo(100L);
        assertThat(taskJson.get("taskId").asLong()).isEqualTo(9L);
        assertThat(taskJson.get("userId").asLong()).isEqualTo(77L);
    }

    @Test
    void rolledBackTransactionDoesNotPublishToKafkaOrStomp() {
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        WorkflowEventProducer workflowEventProducer = mock(WorkflowEventProducer.class);
        TaskEventProducer taskEventProducer = mock(TaskEventProducer.class);

        WorkflowEventPublisher publisher = new WorkflowEventPublisher(messagingTemplate);
        publisher.setWorkflowEventProducer(workflowEventProducer);
        publisher.setTaskEventProducer(taskEventProducer);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            publisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(50L).status("FAILED").userId(10L).build());
            publisher.publishTaskUpdate(TaskExecutionEvent.builder()
                    .workflowId(50L).taskId(1L).status("FAILED").build(), 10L);

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        } finally {
            TransactionSynchronizationManager.clear();
        }

        verifyNoInteractions(messagingTemplate, workflowEventProducer, taskEventProducer);
    }

    @Test
    void orchestratorStompConsumersStripUserIdAndSuppressPublisherDuplicates() throws Exception {
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        WorkflowRepository workflowRepository = mock(WorkflowRepository.class);
        ExecutionEventRepository executionEventRepository = mock(ExecutionEventRepository.class);

        WorkflowEventConsumer wfConsumer = new WorkflowEventConsumer(messagingTemplate, workflowRepository);
        // Event with eventId (emitted by WorkflowEventPublisher) does not duplicate local STOMP
        wfConsumer.consume(WorkflowRealtimeEvent.builder()
                .workflowId(11L).status("RUNNING").eventId("evt-1").userId(88L).build());
        verifyNoInteractions(messagingTemplate);

        // Legacy event without eventId strips userId before local STOMP
        wfConsumer.consume(WorkflowRealtimeEvent.builder()
                .workflowId(11L).workflowName("WF").status("CREATED").userId(88L).build());
        ArgumentCaptor<Object> wfStomp = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/11"), wfStomp.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("88"), eq("/queue/workflows"), any());
        assertThat(objectMapper.writeValueAsString(wfStomp.getValue())).doesNotContain("userId");

        // TaskEventConsumer strips userId before local STOMP while routing /user/queue/tasks
        clearInvocations(messagingTemplate);
        TaskEventConsumer taskConsumer = new TaskEventConsumer(
                messagingTemplate, executionEventRepository, null, workflowRepository);
        when(executionEventRepository.existsByWorkflowIdAndEventId(11L, "task-evt-1")).thenReturn(false);
        when(workflowRepository.findById(11L)).thenReturn(Optional.empty());

        taskConsumer.consume(TaskExecutionEvent.builder()
                .workflowId(11L).taskId(5L).taskName("step").status("COMPLETED")
                .eventId("task-evt-1").userId(88L).build());

        ArgumentCaptor<Object> taskStomp = ArgumentCaptor.forClass(Object.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/workflows/11/tasks"), taskStomp.capture());
        verify(messagingTemplate).convertAndSendToUser(eq("88"), eq("/queue/tasks"), any());
        assertThat(objectMapper.writeValueAsString(taskStomp.getValue())).doesNotContain("userId");
    }

    @Test
    void saturatedExecutorLogsAndDropsOldestNonBlockingAndShutdownIsClean() throws Exception {
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        WorkflowEventProducer workflowEventProducer = mock(WorkflowEventProducer.class);
        java.util.concurrent.CountDownLatch firstStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            firstStarted.countDown();
            releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        }).doNothing().when(workflowEventProducer).publishWorkflowEvent(any());

        WorkflowEventPublisher publisher = new WorkflowEventPublisher(messagingTemplate);
        publisher.setWorkflowEventProducer(workflowEventProducer);
        java.util.concurrent.atomic.AtomicLong drops = new java.util.concurrent.atomic.AtomicLong(0);
        java.util.concurrent.ThreadPoolExecutor smallPool =
                WorkflowEventPublisher.createKafkaPublishExecutor(1, 1, 1, drops);
        publisher.setKafkaPublishExecutor(smallPool);

        try {
            // Task 1 occupies the single worker thread
            publisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(1L).status("RUNNING").userId(10L).build());
            assertThat(firstStarted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            // Task 2 fills queue (capacity=1), Task 3 evicts Task 2 without blocking caller
            publisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(2L).status("RUNNING").userId(10L).build());
            publisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(3L).status("RUNNING").userId(10L).build());

            assertThat(drops.get()).isGreaterThanOrEqualTo(1L);
        } finally {
            releaseFirst.countDown();
            smallPool.shutdownNow();
            publisher.shutdownKafkaPublishExecutor();
        }
    }
}
