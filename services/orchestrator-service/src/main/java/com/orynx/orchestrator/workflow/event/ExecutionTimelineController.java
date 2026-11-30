package com.orynx.orchestrator.workflow.event;

import com.orynx.orchestrator.workflow.event.dto.ExecutionTimelineResponse;
import com.orynx.orchestrator.workflow.event.dto.TimelineCursorPageResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/timeline")
@RequiredArgsConstructor
public class ExecutionTimelineController {

    private final ExecutionTimelineService executionTimelineService;

    @GetMapping("/{workflowId}")
    public Page<ExecutionTimelineResponse> getTimeline(
            @PathVariable Long workflowId,
            Pageable pageable
    ) {
        return executionTimelineService.getWorkflowTimeline(workflowId, pageable);
    }

    @GetMapping("/{workflowId}/events")
    public TimelineCursorPageResponse getFilteredTimeline(
            @PathVariable Long workflowId,
            @RequestParam(required = false) Long taskId,
            @RequestParam(required = false) Long executionId,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) Long fromTs,
            @RequestParam(required = false) Long toTs,
            @RequestParam(required = false) Long cursorTs,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(required = false) Integer size
    ) {
        return executionTimelineService.getFilteredTimeline(
                workflowId, taskId, executionId, eventType, category, outcome,
                fromTs, toTs, cursorTs, cursorId, size
        );
    }
}
