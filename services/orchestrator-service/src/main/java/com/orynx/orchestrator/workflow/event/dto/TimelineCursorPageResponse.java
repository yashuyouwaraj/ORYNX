package com.orynx.orchestrator.workflow.event.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Step 40: Cursor-paginated workflow event timeline response.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TimelineCursorPageResponse {
    private List<ExecutionTimelineResponse> content;
    private int size;
    private boolean hasMore;
    private Long nextCursorTs;
    private Long nextCursorId;
}
