package com.orynx.orchestrator.workflow;

import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.DashboardSummaryResponse;
import com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest;
import com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse;
import com.orynx.orchestrator.workflow.dto.WorkflowVersionSummaryResponse;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowAnalyticsResponse;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;

@RestController
@RequestMapping("/api/v1/workflows")
@RequiredArgsConstructor
public class WorkflowController {
    private final WorkflowService workflowService;

    @PostMapping
    public Workflow createWorkflow(@Valid @RequestBody CreateWorkflowRequest request){
        return workflowService.createWorkflow(request);
    }

    @PutMapping("/{id}")
    public WorkflowVersionDetailResponse updateWorkflow(
            @PathVariable Long id,
            @Valid @RequestBody UpdateWorkflowRequest request
    ) {
        return workflowService.updateWorkflow(id, request);
    }

    @GetMapping("/{id}/versions")
    public List<WorkflowVersionSummaryResponse> getWorkflowVersions(@PathVariable Long id) {
        return workflowService.getWorkflowVersions(id);
    }

    @GetMapping("/{id}/versions/{versionNumber}")
    public WorkflowVersionDetailResponse getWorkflowVersion(
            @PathVariable Long id,
            @PathVariable Integer versionNumber
    ) {
        return workflowService.getWorkflowVersion(id, versionNumber);
    }

    @PatchMapping("/{id}/start")
    public Workflow startWorkflow(
            @PathVariable Long id,
            @RequestParam(required = false) Integer versionNumber
    ){
        if (versionNumber != null && versionNumber < 1) {
            throw new IllegalArgumentException("versionNumber must be >= 1");
        }
        return versionNumber != null
                ? workflowService.startWorkflow(id, versionNumber, com.orynx.orchestrator.common.security.UserContext.getUserId())
                : workflowService.startWorkflow(id);
    }

    @PostMapping("/{id}/executions")
    public WorkflowExecutionResponse startExecution(
            @PathVariable Long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) StartWorkflowExecutionRequest request
    ) {
        return workflowService.startTriggeredExecution(
                id,
                request,
                com.orynx.orchestrator.common.security.UserContext.getUserId(),
                false,
                idempotencyKey,
                "MANUAL"
        );
    }

    @GetMapping
    public Page<Workflow> getAllWorkflows(
            Pageable pageable,
            @RequestParam(required = false) String orgKey
    ){
        return workflowService.getAllWorkflows(
                pageable,
                com.orynx.orchestrator.common.security.UserContext.getUserId(),
                orgKey
        );
    }

    @GetMapping("/{id}")
    public Workflow getWorkflow(@PathVariable Long id){
        return workflowService.getWorkflow(id);
    }

    @GetMapping("/status/{status}")
    public Page<Workflow> getWorkflowsByStatus(
            @PathVariable WorkflowStatus status,
            Pageable pageable,
            @RequestParam(required = false) String orgKey
    ){
        return workflowService.getWorkflowsByStatus(
                status,
                pageable,
                com.orynx.orchestrator.common.security.UserContext.getUserId(),
                orgKey
        );
    }

    @GetMapping("/{id}/tasks")
    public Page<WorkflowTask> getWorkflowTasks(@PathVariable Long id, Pageable pageable){
        return workflowService.getWorkflowTasks(id, pageable);
    }

    @GetMapping("/dashboard/summary")
    public DashboardSummaryResponse getDashboardSummary(@RequestParam(required = false) String orgKey){
        return workflowService.getDashboardSummary(
                com.orynx.orchestrator.common.security.UserContext.getUserId(),
                orgKey
        );
    }

    @GetMapping("/{id}/executions")
    public Page<WorkflowExecutionResponse> getWorkflowExecutionHistory(@PathVariable Long id, Pageable pageable){
        return workflowService.getWorkflowExecutionHistory(id, pageable);
    }

    @GetMapping("/{id}/executions/{executionId}")
    public WorkflowExecutionResponse getWorkflowExecution(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.getExecutionById(id, executionId);
    }

    @GetMapping("/{id}/executions/{executionId}/tasks")
    public List<WorkflowTask> getExecutionTasks(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.getExecutionTasks(id, executionId);
    }

    @GetMapping("/{id}/executions/{executionId}/children")
    public List<WorkflowExecutionResponse> getChildExecutions(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.getChildExecutions(id, executionId);
    }

    @GetMapping("/{id}/analytics")
    public WorkflowAnalyticsResponse getWorkflowAnalytics(
            @PathVariable Long id
    ){
        return workflowService.getWorkflowAnalytics(id);
    }

    @PatchMapping("/{id}/cancel")
    public Workflow cancelWorkflow(@PathVariable Long id){
        return workflowService.cancelWorkflow(id);
    }

    @PatchMapping("/{id}/executions/{executionId}/cancel")
    public WorkflowExecutionResponse cancelExecution(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.cancelExecution(id, executionId);
    }

    @PatchMapping("/{id}/pause")
    public Workflow pauseWorkflow(@PathVariable Long id){
        return workflowService.pauseWorkflow(id);
    }

    @PatchMapping("/{id}/executions/{executionId}/pause")
    public WorkflowExecutionResponse pauseExecution(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.pauseExecution(id, executionId);
    }

    @PatchMapping("/{id}/resume")
    public Workflow resumeWorkflow(@PathVariable Long id){
        return workflowService.resumeWorkflow(id);
    }

    @PatchMapping("/{id}/executions/{executionId}/resume")
    public WorkflowExecutionResponse resumeExecution(
            @PathVariable Long id,
            @PathVariable Long executionId
    ) {
        return workflowService.resumeExecution(id, executionId);
    }

    @PatchMapping("/{id}/retry")
    public Workflow retryWorkflow(@PathVariable Long id) {
        return workflowService.retryWorkflow(id);
    }

}
