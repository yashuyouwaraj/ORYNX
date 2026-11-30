package com.orynx.orchestrator.workflow.event;

import com.orynx.orchestrator.common.util.PaginationUtils;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.event.dto.ExecutionTimelineResponse;
import com.orynx.orchestrator.workflow.event.dto.TimelineCursorPageResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@Service
public class ExecutionTimelineService {
    private static final Sort DEFAULT_TIMELINE_SORT = Sort.by(
            Sort.Order.desc("timestamp"),
            Sort.Order.desc("id")
    );

    private final ExecutionEventRepository executionEventRepository;
    private final WorkflowService workflowService;
    private final MeterRegistry meterRegistry;

    public ExecutionTimelineService(ExecutionEventRepository executionEventRepository) {
        this(executionEventRepository, null, null);
    }

    public ExecutionTimelineService(
            ExecutionEventRepository executionEventRepository,
            WorkflowService workflowService
    ) {
        this(executionEventRepository, workflowService, null);
    }

    @Autowired
    public ExecutionTimelineService(
            ExecutionEventRepository executionEventRepository,
            WorkflowService workflowService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.executionEventRepository = executionEventRepository;
        this.workflowService = workflowService;
        this.meterRegistry = meterRegistry;
    }

    @Transactional(readOnly = true)
    public Page<ExecutionTimelineResponse> getWorkflowTimeline(Long workflowId, Pageable pageable) {
        long startNanos = System.nanoTime();
        try {
            if (workflowService != null) {
                workflowService.getWorkflow(workflowId);
            }
            Pageable normalized = PaginationUtils.normalize(
                    pageable,
                    DEFAULT_TIMELINE_SORT,
                    PaginationUtils.TIMELINE_SORT_FIELDS
            );
            return executionEventRepository.findByWorkflowId(workflowId, normalized)
                    .map(ExecutionTimelineService::toResponse);
        } finally {
            recordQueryLatency(startNanos);
        }
    }

    @Transactional(readOnly = true)
    public List<ExecutionTimelineResponse> getWorkflowTimeline(Long workflowId) {
        return getWorkflowTimeline(workflowId, PageRequest.of(0, PaginationUtils.DEFAULT_PAGE_SIZE))
                .getContent();
    }

    @Transactional(readOnly = true)
    public TimelineCursorPageResponse getFilteredTimeline(
            Long workflowId,
            Long taskId,
            Long executionId,
            String eventType,
            String category,
            String outcome,
            Long fromTs,
            Long toTs,
            Long cursorTs,
            Long cursorId,
            Integer size
    ) {
        long startNanos = System.nanoTime();
        try {
            if (workflowService != null) {
                workflowService.getWorkflow(workflowId);
            }
            int boundedSize = size == null
                    ? PaginationUtils.DEFAULT_PAGE_SIZE
                    : Math.min(Math.max(1, size), PaginationUtils.MAX_PAGE_SIZE);

            if ((cursorTs == null) != (cursorId == null)) {
                throw new IllegalArgumentException("Both cursorTs and cursorId must be provided together");
            }
            if (fromTs != null && toTs != null && fromTs > toTs) {
                throw new IllegalArgumentException("fromTs must not exceed toTs");
            }

            List<ExecutionEvent> rows = executionEventRepository.findTimelineEvents(
                    workflowId,
                    taskId,
                    executionId,
                    normalizeFilter(eventType),
                    normalizeFilter(category),
                    normalizeFilter(outcome),
                    fromTs,
                    toTs,
                    cursorTs,
                    cursorId,
                    PageRequest.of(0, boundedSize + 1)
            );

            boolean hasMore = rows.size() > boundedSize;
            List<ExecutionEvent> pageRows = hasMore ? rows.subList(0, boundedSize) : rows;
            List<ExecutionTimelineResponse> content = pageRows.stream()
                    .map(ExecutionTimelineService::toResponse)
                    .toList();

            Long nextTs = null;
            Long nextId = null;
            if (hasMore && !pageRows.isEmpty()) {
                ExecutionEvent last = pageRows.get(pageRows.size() - 1);
                nextTs = last.getTimestamp();
                nextId = last.getId();
            }

            return TimelineCursorPageResponse.builder()
                    .content(content)
                    .size(boundedSize)
                    .hasMore(hasMore)
                    .nextCursorTs(nextTs)
                    .nextCursorId(nextId)
                    .build();
        } finally {
            recordQueryLatency(startNanos);
        }
    }

    public static ExecutionTimelineResponse toResponse(ExecutionEvent event) {
        return ExecutionTimelineResponse.builder()
                .id(event.getId())
                .eventId(event.getEventId())
                .workflowId(event.getWorkflowId())
                .taskId(event.getTaskId())
                .executionId(event.getExecutionId())
                .taskName(event.getTaskName())
                .status(event.getStatus())
                .timestamp(event.getTimestamp())
                .eventType(event.getEventType())
                .eventCategory(event.getEventCategory())
                .sourceService(event.getSourceService())
                .actorType(event.getActorType())
                .actorId(event.getActorId())
                .previousState(event.getPreviousState())
                .newState(event.getNewState())
                .outcome(event.getOutcome())
                .correlationId(event.getCorrelationId())
                .causationId(event.getCausationId())
                .generation(event.getGeneration())
                .attemptNumber(event.getAttemptNumber())
                .errorCode(event.getErrorCode())
                .message(event.getMessage())
                .metadataJson(event.getMetadataJson())
                .traceId(event.getTraceId())
                .spanId(event.getSpanId())
                .schemaVersion(event.getSchemaVersion())
                .build();
    }

    private static String normalizeFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private void recordQueryLatency(long startNanos) {
        if (meterRegistry != null) {
            Timer.builder("orynx.workflow.events.query.latency")
                    .register(meterRegistry)
                    .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        }
    }
}
