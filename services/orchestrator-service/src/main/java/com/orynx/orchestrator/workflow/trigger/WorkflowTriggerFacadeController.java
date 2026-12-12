package com.orynx.orchestrator.workflow.trigger;

import com.orynx.orchestrator.workflow.trigger.dto.WorkflowTriggersResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/workflows/{workflowId}/triggers")
@RequiredArgsConstructor
public class WorkflowTriggerFacadeController {

    private final WorkflowTriggerFacadeService triggerFacadeService;

    @GetMapping
    public WorkflowTriggersResponse getWorkflowTriggers(
            @PathVariable Long workflowId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size
    ) {
        // All three authoritative stores support id ordering. A common bounded
        // request prevents a schedule-only sort from breaking webhook/form queries.
        Pageable pageable = PageRequest.of(
                Math.max(0, page),
                Math.max(1, Math.min(100, size)),
                Sort.by(Sort.Direction.DESC, "id")
        );
        return triggerFacadeService.getWorkflowTriggers(workflowId, pageable);
    }
}
