package com.orynx.execution.kafka;

import com.orynx.execution.coordination.ExecutionCoordinationService;
import com.orynx.execution.event.dto.WorkflowCancelledEvent;
import com.orynx.execution.event.dto.WorkflowPausedEvent;
import com.orynx.execution.event.dto.WorkflowResumedEvent;
import com.orynx.execution.execution.ActiveExecutionTracker;
import com.orynx.execution.execution.WorkflowCancellationRegistry;
import com.orynx.execution.execution.WorkflowPauseRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

import static org.mockito.Mockito.*;

class Step33aControlEventFencingUnitTest {

    @Test
    void pauseConsumerRejectsUnversionedEventsByDefaultAndSkipsInMemoryMutationWhenFenced() {
        WorkflowPauseRegistry pauseRegistry = mock(WorkflowPauseRegistry.class);
        ActiveExecutionTracker tracker = mock(ActiveExecutionTracker.class);
        ExecutionCoordinationService coord = mock(ExecutionCoordinationService.class);
        Acknowledgment ack = mock(Acknowledgment.class);

        WorkflowPauseConsumer consumer = new WorkflowPauseConsumer(pauseRegistry, tracker, coord);

        // Unversioned event rejected fail-closed
        consumer.consume(WorkflowPausedEvent.builder().workflowId(10L).workflowName("wf").eventId("e1").build(), ack);
        verifyNoInteractions(coord, tracker, pauseRegistry);
        verify(ack, times(1)).acknowledge();

        // Versioned event fenced by coordination -> no in-memory mutation
        when(coord.markPausedFenced(10L, "wf", 1L, null)).thenReturn(false);
        consumer.consume(WorkflowPausedEvent.builder().workflowId(10L).workflowName("wf").eventId("e2").generation(1L).build(), ack);
        verify(coord).markPausedFenced(10L, "wf", 1L, null);
        verifyNoInteractions(tracker, pauseRegistry);

        // Versioned event applied -> mutates in-memory tracker & registry
        when(coord.markPausedFenced(10L, "wf", 2L, null)).thenReturn(true);
        consumer.consume(WorkflowPausedEvent.builder().workflowId(10L).workflowName("wf").eventId("e3").generation(2L).build(), ack);
        verify(tracker).pause(10L);
        verify(pauseRegistry).pause(10L);
    }

    @Test
    void resumeConsumerRejectsUnversionedByDefaultAndSkipsClearWhenFenced() {
        WorkflowPauseRegistry pauseRegistry = mock(WorkflowPauseRegistry.class);
        ActiveExecutionTracker tracker = mock(ActiveExecutionTracker.class);
        ExecutionCoordinationService coord = mock(ExecutionCoordinationService.class);
        Acknowledgment ack = mock(Acknowledgment.class);

        WorkflowResumeConsumer consumer = new WorkflowResumeConsumer(pauseRegistry, coord, tracker);

        // Unversioned rejected
        consumer.consumeWorkflowResumed(WorkflowResumedEvent.builder().workflowId(20L).workflowName("wf").eventId("r1").build(), ack);
        verifyNoInteractions(coord, tracker, pauseRegistry);

        // Same-generation fenced -> does NOT clear pause
        when(coord.markResumedFenced(20L, 2L)).thenReturn(false);
        consumer.consumeWorkflowResumed(WorkflowResumedEvent.builder().workflowId(20L).workflowName("wf").eventId("r2").generation(2L).build(), ack);
        verifyNoInteractions(tracker, pauseRegistry);

        // Higher-generation applied -> clears pause
        when(coord.markResumedFenced(20L, 3L)).thenReturn(true);
        consumer.consumeWorkflowResumed(WorkflowResumedEvent.builder().workflowId(20L).workflowName("wf").eventId("r3").generation(3L).build(), ack);
        verify(tracker).clearPause(20L);
        verify(pauseRegistry).clear(20L);
    }

    @Test
    void cancellationConsumerRejectsUnversionedByDefaultAndAllowsLegacyOnlyWhenEnabled() {
        WorkflowCancellationRegistry registry = mock(WorkflowCancellationRegistry.class);
        ActiveExecutionTracker tracker = mock(ActiveExecutionTracker.class);
        ExecutionCoordinationService coord = mock(ExecutionCoordinationService.class);
        Acknowledgment ack = mock(Acknowledgment.class);

        WorkflowCancellationConsumer consumer = new WorkflowCancellationConsumer(registry, tracker, coord);

        // Default fail-closed
        consumer.consume(WorkflowCancelledEvent.builder().workflowId(30L).workflowName("wf").eventId("c1").build(), ack);
        verifyNoInteractions(coord, tracker, registry);

        // Explicit legacy compatibility escape hatch
        consumer.setAllowUnversionedLegacy(true);
        consumer.consume(WorkflowCancelledEvent.builder().workflowId(30L).workflowName("wf").eventId("c2").build(), ack);
        verify(coord).markCancelled(30L);
        verify(tracker).cancel(30L);
        verify(registry).cancel(30L);
    }
}
