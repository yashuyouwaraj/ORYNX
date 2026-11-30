package com.orynx.orchestrator.workflow.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.event.dto.TimelineCursorPageResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class Step40WorkflowEventHistoryTest {

    @Mock
    private ExecutionEventRepository executionEventRepository;

    @Mock
    private WorkflowService workflowService;

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void recorderSanitizesSecretsAndForbiddenMetadataKeysAndRecordsMetrics() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        WorkflowEventRecorder recorder = new WorkflowEventRecorder(
                executionEventRepository,
                new ObjectMapper(),
                meterRegistry
        );
        when(executionEventRepository.existsByWorkflowIdAndEventId(10L, "evt-1")).thenReturn(false);
        when(executionEventRepository.save(any(ExecutionEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        UserContext.set(99L, "alice@orynx.test");

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("attempt", 2);
        metadata.put("token", "secret-jwt-value");
        metadata.put("password", "hunter2");
        metadata.put("note", "Bearer eyJhbGciOiJIUzI1NiJ9.abc.def");
        metadata.put("nested", Map.of(
                "apiKey", "sk-live-999",
                "endpoint", "https://svc:superpass@internal.orynx/run",
                "safeKey", "ok"
        ));
        metadata.put("items", List.of("Bearer secret-in-list", "normal-item"));

        ExecutionEvent saved = recorder.record(
                WorkflowEventRecorder.RecordRequest.builder()
                        .eventId("evt-1")
                        .workflowId(10L)
                        .taskId(20L)
                        .executionId(30L)
                        .taskName("extract")
                        .eventType("TASK_FAILED")
                        .eventCategory("TASK")
                        .sourceService("orchestrator-service")
                        .actorType("USER")
                        .previousState("RUNNING")
                        .newState("FAILED")
                        .outcome("FAILURE")
                        .attemptNumber(2)
                        .errorCode("UPSTREAM_500")
                        .message("Authorization: Bearer super-secret-token failed")
                        .metadata(metadata)
                        .build()
        );

        assertThat(saved).isNotNull();
        assertThat(saved.getActorId()).isEqualTo("user:99");
        assertThat(saved.getMessage()).doesNotContain("super-secret-token");
        assertThat(saved.getMetadataJson()).contains("\"attempt\":2");
        assertThat(saved.getMetadataJson()).contains("\"safeKey\":\"ok\"");
        assertThat(saved.getMetadataJson()).doesNotContain("hunter2");
        assertThat(saved.getMetadataJson()).doesNotContain("secret-jwt-value");
        assertThat(saved.getMetadataJson()).doesNotContain("eyJhbGciOiJIUzI1NiJ9");
        assertThat(saved.getMetadataJson()).doesNotContain("sk-live-999");
        assertThat(saved.getMetadataJson()).doesNotContain("superpass");
        assertThat(saved.getMetadataJson()).doesNotContain("secret-in-list");
        assertThat(
                meterRegistry.get("orynx.workflow.events.recorded")
                        .tag("category", "task")
                        .tag("outcome", "failure")
                        .counter()
                        .count()
        ).isEqualTo(1.0d);
    }

    @Test
    void recorderIsIdempotentOnDuplicateEventIdAndDataIntegrityConflict() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        WorkflowEventRecorder recorder = new WorkflowEventRecorder(
                executionEventRepository,
                new ObjectMapper(),
                meterRegistry
        );
        when(executionEventRepository.existsByWorkflowIdAndEventId(10L, "dup-1")).thenReturn(true);

        ExecutionEvent skipped = recorder.record(
                WorkflowEventRecorder.RecordRequest.builder()
                        .eventId("dup-1")
                        .workflowId(10L)
                        .eventType("WORKFLOW_STARTED")
                        .build()
        );
        assertThat(skipped).isNull();

        when(executionEventRepository.existsByWorkflowIdAndEventId(10L, "race-1")).thenReturn(false);
        when(executionEventRepository.save(any(ExecutionEvent.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));

        ExecutionEvent raceHandled = recorder.record(
                WorkflowEventRecorder.RecordRequest.builder()
                        .eventId("race-1")
                        .workflowId(10L)
                        .eventType("WORKFLOW_STARTED")
                        .build()
        );
        assertThat(raceHandled).isNull();
    }

    @Test
    void timelineServiceEnforcesOwnershipCursorPairsAndPagination() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ExecutionTimelineService service = new ExecutionTimelineService(
                executionEventRepository,
                workflowService,
                meterRegistry
        );

        when(workflowService.getWorkflow(42L))
                .thenThrow(new UnauthorizedException("Forbidden workflow access"));

        assertThatThrownBy(() -> service.getFilteredTimeline(
                42L, null, null, null, null, null, null, null, null, null, 20
        )).isInstanceOf(UnauthorizedException.class);
        verifyNoInteractions(executionEventRepository);

        when(workflowService.getWorkflow(7L))
                .thenReturn(Workflow.builder().id(7L).name("wf-7").userId(1L).build());

        assertThatThrownBy(() -> service.getFilteredTimeline(
                7L, null, null, null, null, null, null, null, 1000L, null, 20
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cursorTs and cursorId");

        ExecutionEvent e1 = ExecutionEvent.builder()
                .id(103L).workflowId(7L).eventType("TASK_COMPLETED").status("COMPLETED").timestamp(3000L).build();
        ExecutionEvent e2 = ExecutionEvent.builder()
                .id(102L).workflowId(7L).eventType("TASK_STARTED").status("RUNNING").timestamp(2000L).build();
        ExecutionEvent e3 = ExecutionEvent.builder()
                .id(101L).workflowId(7L).eventType("WORKFLOW_STARTED").status("RUNNING").timestamp(1000L).build();

        when(executionEventRepository.findTimelineEvents(
                eq(7L), eq(5L), eq(9L), eq("TASK_COMPLETED"), eq("TASK"), eq("SUCCESS"),
                eq(500L), eq(4000L), eq(5000L), eq(200L), any(Pageable.class)
        )).thenReturn(List.of(e1, e2, e3));

        TimelineCursorPageResponse page = service.getFilteredTimeline(
                7L, 5L, 9L, "task_completed", "task", "success", 500L, 4000L, 5000L, 200L, 2
        );

        assertThat(page.isHasMore()).isTrue();
        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getNextCursorTs()).isEqualTo(2000L);
        assertThat(page.getNextCursorId()).isEqualTo(102L);
        assertThat(meterRegistry.get("orynx.workflow.events.query.latency").timer().count()).isEqualTo(3L);

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(executionEventRepository).findTimelineEvents(
                eq(7L), eq(5L), eq(9L), eq("TASK_COMPLETED"), eq("TASK"), eq("SUCCESS"),
                eq(500L), eq(4000L), eq(5000L), eq(200L), pageableCaptor.capture()
        );
        assertThat(pageableCaptor.getValue().getPageSize()).isEqualTo(3);
    }
}
