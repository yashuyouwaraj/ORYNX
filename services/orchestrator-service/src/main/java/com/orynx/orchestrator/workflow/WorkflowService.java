package com.orynx.orchestrator.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.metrics.WorkflowMetrics;
import com.orynx.orchestrator.common.observability.WorkflowTracingHelper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.common.util.PaginationUtils;
import com.orynx.orchestrator.event.dto.WorkflowCancelledEvent;
import com.orynx.orchestrator.event.dto.WorkflowPausedEvent;
import com.orynx.orchestrator.event.dto.WorkflowResumedEvent;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.*;
import com.orynx.orchestrator.workflow.dag.DagValidator;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.DashboardSummaryResponse;
import com.orynx.orchestrator.workflow.event.WorkflowCreatedEvent;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionEvent;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowAnalyticsResponse;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskDependency;
import com.orynx.orchestrator.workflow.task.WorkflowTaskDependencyRepository;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class WorkflowService {
    private final WorkflowRepository workflowRepository;
    private final KafkaProducer kafkaProducer;
    private final WorkflowEventPublisher workflowEventPublisher;
    private final WorkflowTaskRepository workflowTaskRepository;
    private final WorkflowExecutionEngine workflowExecutionEngine;
    private final ExecutionRequestProducer executionRequestProducer;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final WorkflowCancellationProducer workflowCancellationProducer;
    private final WorkflowPauseProducer workflowPauseProducer;
    private final WorkflowResumeProducer workflowResumeProducer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowMetrics workflowMetrics;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.coordination.admission.WorkflowAdmissionController workflowAdmissionController;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowTaskDependencyRepository workflowTaskDependencyRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.secrets.SecretService secretService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.outbox.OutboxWriter outboxWriter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.agent.org.MissionLifecycleService missionLifecycleService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.enterprise.EnterpriseService enterpriseService;

    private void syncMissionLifecycle(
            Long workflowId,
            WorkflowStatus status,
            Long generation,
            String reason,
            String correlationId
    ) {
        if (missionLifecycleService != null && workflowId != null && status != null) {
            missionLifecycleService.syncFromWorkflowStatus(workflowId, status, generation, reason, correlationId);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.workflow.version.WorkflowVersionRepository workflowVersionRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.hitl.HumanWaitRepository humanWaitRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.agent.AgentService agentService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.memory.OrganizationalMemoryService organizationalMemoryService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Value("${orynx.execution.default-max-concurrent-per-workflow:10}")
    private int defaultMaxConcurrentExecutions = 10;

    public void setWorkflowEventRecorder(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder) {
        this.workflowEventRecorder = workflowEventRecorder;
    }

    public void setWorkflowVersionRepository(com.orynx.orchestrator.workflow.version.WorkflowVersionRepository workflowVersionRepository) {
        this.workflowVersionRepository = workflowVersionRepository;
    }

    private final DagValidator dagValidator = new DagValidator();
    private final ObjectMapper dagObjectMapper = new ObjectMapper();

    public void setWorkflowAdmissionController(com.orynx.orchestrator.coordination.admission.WorkflowAdmissionController workflowAdmissionController) {
        this.workflowAdmissionController = workflowAdmissionController;
    }

    public void setOutboxWriter(com.orynx.orchestrator.outbox.OutboxWriter outboxWriter) {
        this.outboxWriter = outboxWriter;
    }

    @Transactional
    public Workflow createWorkflow(CreateWorkflowRequest request) {
        return createWorkflow(request, UserContext.getUserId());
    }

    @Transactional
    public Workflow createWorkflow(CreateWorkflowRequest request, Long userId) {
        log.info("Creating workflow: {} for userId: {}", request.getName(), userId);

        DagValidator.ValidatedDag validatedDag = null;
        if (request.getTasks() != null && !request.getTasks().isEmpty()) {
            validatedDag = dagValidator.validateAndNormalize(request.getTasks());
            validateSecretOwnership(validatedDag, userId);
            validateAgentAssignments(validatedDag, userId);
        }

        Workflow dependsOn = null;
        if (request.getDependsOnWorkflowId() != null) {
            dependsOn = getWorkflow(request.getDependsOnWorkflowId(), userId);
        }
        if (Boolean.TRUE.equals(request.getAutoTriggerOnDependency()) && dependsOn == null) {
            throw new IllegalArgumentException("autoTriggerOnDependency requires dependsOnWorkflowId");
        }

        Long orgRefId = null;
        if (enterpriseService != null) {
            orgRefId = enterpriseService.resolveOrgForCreate(userId, request.getOrgKey());
        }
        if (dependsOn != null && orgRefId != null && dependsOn.getOrgRefId() != null
                && !Objects.equals(orgRefId, dependsOn.getOrgRefId())) {
            throw new UnauthorizedException("Cross-organization workflow dependency is denied");
        }

        Workflow workflow = Workflow.builder()
                .name(request.getName())
                .scheduledAt(request.getScheduledAt())
                .scheduled(request.getScheduledAt() != null)
                .goal(request.getGoal())
                .status(WorkflowStatus.CREATED)
                .dependsOnWorkflow(dependsOn)
                .autoTriggerOnDependency(Boolean.TRUE.equals(request.getAutoTriggerOnDependency()))
                .userId(userId)
                .orgRefId(orgRefId)
                .build();

        Workflow savedWorkflow = workflowRepository.save(workflow);

        if (validatedDag != null) {
            persistValidatedDagTasks(savedWorkflow, validatedDag);
        } else {
            createWorkflowTasks(savedWorkflow);
        }

        if (workflowVersionRepository != null) {
            List<WorkflowTask> persistedTasks = workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(savedWorkflow.getId());
            List<TaskExecutionRequest> canonicalTasks = persistedTasks.stream()
                    .map(this::toTaskExecutionRequest)
                    .toList();
            com.orynx.orchestrator.workflow.version.WorkflowVersion v1 = persistNewVersion(
                    savedWorkflow,
                    1,
                    savedWorkflow.getName(),
                    savedWorkflow.getGoal(),
                    savedWorkflow.getScheduledAt(),
                    dependsOn != null ? dependsOn.getId() : null,
                    savedWorkflow.getAutoTriggerOnDependency(),
                    canonicalTasks,
                    userId
            );
            savedWorkflow.setCurrentVersion(1);
            savedWorkflow.setCurrentVersionId(v1.getId());
            savedWorkflow = workflowRepository.save(savedWorkflow);
        }

        try (WorkflowTracingHelper.MdcScope ignored =
                     WorkflowTracingHelper.scopedWorkflowLifecycle(savedWorkflow.getId(), null, null, "CREATED")) {
            WorkflowCreatedEvent event = WorkflowCreatedEvent.builder()
                    .workflowId(savedWorkflow.getId())
                    .workflowName(savedWorkflow.getName())
                    .goal(savedWorkflow.getGoal())
                    .build();

            runAfterCommit(() -> kafkaProducer.publishWorkflowCreatedEvent(event));

            WorkflowExecutionEvent executionEvent = WorkflowExecutionEvent.builder()
                    .workflowId(savedWorkflow.getId())
                    .workflowName(savedWorkflow.getName())
                    .status(savedWorkflow.getStatus().name())
                    .userId(savedWorkflow.getUserId())
                    .build();

            workflowEventPublisher.publishWorkflowUpdate(executionEvent);

            recordLifecycleEvent(
                    savedWorkflow.getId(), null, null, null,
                    "WORKFLOW_CREATED", "WORKFLOW", "USER",
                    null, savedWorkflow.getStatus().name(), "SUCCESS",
                    null, null,
                    "Workflow created: " + savedWorkflow.getName(),
                    java.util.Map.of("scheduled", Boolean.TRUE.equals(savedWorkflow.getScheduled()))
            );
            if (Boolean.TRUE.equals(savedWorkflow.getScheduled())) {
                recordLifecycleEvent(
                        savedWorkflow.getId(), null, null, null,
                        "WORKFLOW_SCHEDULED", "WORKFLOW", "USER",
                        null, savedWorkflow.getStatus().name(), "INFO",
                        null, null,
                        "Workflow scheduled for deferred execution",
                        null
                );
            }
        }

        if (workflowMetrics != null) {
            workflowMetrics.recordWorkflowCreated();
        }

        return savedWorkflow;
    }

    @Transactional
    public Workflow startWorkflow(Long workflowId) {
        return startWorkflow(workflowId, null, UserContext.getUserId());
    }

    @Transactional
    public Workflow startWorkflow(Long workflowId, Long userId) {
        return startWorkflow(workflowId, null, userId);
    }

    @Transactional
    public Workflow startWorkflow(Long workflowId, Integer versionNumber, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);
        if (enterpriseService != null && workflow.getOrgRefId() != null) {
            enterpriseService.verifyOrgAccess(userId, workflow.getOrgRefId(), true);
        }

        if (workflow.getStatus() != WorkflowStatus.CREATED) {
            if (workflow.getStatus() == WorkflowStatus.RUNNING) {
                throw new IllegalStateException("Cannot start workflow: workflow is already RUNNING");
            } else if (workflow.getStatus() == WorkflowStatus.PAUSED) {
                throw new IllegalStateException("Cannot start workflow: workflow is PAUSED. Use resume instead.");
            } else if (workflow.getStatus() == WorkflowStatus.FAILED) {
                throw new IllegalStateException("Cannot start workflow: workflow is in terminal state FAILED. Use retry instead.");
            } else {
                throw new IllegalStateException("Cannot start workflow: workflow is in terminal state " + workflow.getStatus());
            }
        }

        WorkflowStateValidator.validateTransition(workflow.getStatus(), WorkflowStatus.RUNNING, "start");

        if (workflow.getDependsOnWorkflow() != null) {
            Workflow dependency = workflow.getDependsOnWorkflow();
            if (dependency.getStatus() != WorkflowStatus.COMPLETED) {
                throw new IllegalStateException(String.format(
                        "Cannot start workflow: dependent workflow %d is not COMPLETED (current status: %s)",
                        dependency.getId(), dependency.getStatus()
                ));
            }
        }

        com.orynx.orchestrator.workflow.version.WorkflowVersion preResolvedVersion =
                resolveVersionForStart(workflow, versionNumber);
        List<TaskExecutionRequest> preResolvedTaskRequests =
                resolveTaskRequestsFromVersionOrDb(preResolvedVersion, workflow.getId());
        validateAgentAssignmentsForTasks(preResolvedTaskRequests, workflow.getUserId());

        if (workflowAdmissionController != null) {
            workflowAdmissionController.tryAdmit(workflow.getId(), workflow.getUserId());
        }

        try {
            ensureWorkflowTasksExist(workflow);

            workflow.setStatus(WorkflowStatus.RUNNING);
            workflow.setStartedAt(System.currentTimeMillis());
            if (Boolean.TRUE.equals(workflow.getScheduled())) {
                workflow.setScheduled(false);
            }

            Workflow updatedWorkflow = workflowRepository.save(workflow);
            syncMissionLifecycle(updatedWorkflow.getId(), WorkflowStatus.RUNNING, null, "Workflow started", null);

            com.orynx.orchestrator.workflow.version.WorkflowVersion pinnedVersion = preResolvedVersion;
            List<TaskExecutionRequest> taskRequests = preResolvedTaskRequests.isEmpty()
                    ? resolveTaskRequestsFromVersionOrDb(pinnedVersion, workflow.getId())
                    : preResolvedTaskRequests;

            if (pinnedVersion != null && versionNumber != null && !Objects.equals(versionNumber, updatedWorkflow.getCurrentVersion())) {
                replaceWorkflowTasksFromDefinition(updatedWorkflow, taskRequests);
            }

            WorkflowExecution execution = WorkflowExecution.builder()
                    .workflow(updatedWorkflow)
                    .status(WorkflowStatus.RUNNING)
                    .startedAt(System.currentTimeMillis())
                    .executionGeneration(1L)
                    .versionId(pinnedVersion != null ? pinnedVersion.getId() : null)
                    .versionNumber(pinnedVersion != null ? pinnedVersion.getVersionNumber() : updatedWorkflow.getCurrentVersion())
                    .build();

            WorkflowExecution savedExecution = workflowExecutionRepository.save(execution);
            if (savedExecution == null) {
                savedExecution = execution;
            }
            persistExecutionTasks(savedExecution.getId(), updatedWorkflow.getId(), taskRequests);
            String executionEventId = UUID.randomUUID().toString();

            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    updatedWorkflow.getId(), savedExecution.getId(), 1L, "CREATED->RUNNING", executionEventId)) {
                log.info(
                        "Created execution history record for workflow {} (version={})",
                        updatedWorkflow.getName(),
                        savedExecution.getVersionNumber()
                );

                dispatchExecutionRequest(
                        WorkflowExecutionRequestEvent.builder()
                                .workflowId(workflow.getId())
                                .workflowName(pinnedVersion != null ? pinnedVersion.getName() : workflow.getName())
                                .userId(workflow.getUserId())
                                .tasks(taskRequests)
                                .eventId(executionEventId)
                                .executionId(savedExecution.getId())
                                .resume(false)
                                .executionMode("INITIAL")
                                .generation(1L)
                                .versionId(savedExecution.getVersionId())
                                .versionNumber(savedExecution.getVersionNumber())
                                .build()
                );

                WorkflowExecutionEvent event = WorkflowExecutionEvent.builder()
                        .workflowId(updatedWorkflow.getId())
                        .workflowName(updatedWorkflow.getName())
                        .status(updatedWorkflow.getStatus().name())
                        .userId(updatedWorkflow.getUserId())
                        .generation(1L)
                        .build();

                workflowEventPublisher.publishWorkflowUpdate(event);

                recordLifecycleEvent(
                        updatedWorkflow.getId(), savedExecution.getId(), 1L, executionEventId,
                        "WORKFLOW_STARTED", "WORKFLOW", "USER",
                        WorkflowStatus.CREATED.name(), WorkflowStatus.RUNNING.name(), "INFO",
                        null, null,
                        "Workflow execution started (" + taskRequests.size() + " tasks)",
                        java.util.Map.of("taskCount", taskRequests.size(), "executionMode", "INITIAL")
                );
                recordLifecycleEvent(
                        updatedWorkflow.getId(), savedExecution.getId(), 1L, null,
                        "EXECUTION_ATTEMPT_STARTED", "EXECUTION", "SYSTEM",
                        null, WorkflowStatus.RUNNING.name(), "INFO",
                        1, executionEventId,
                        "Execution attempt #" + savedExecution.getId() + " dispatched",
                        java.util.Map.of("executionMode", "INITIAL")
                );
            }

            if (workflowMetrics != null) {
                workflowMetrics.recordWorkflowStarted();
            }

            return updatedWorkflow;
        } catch (Exception e) {
            if (workflowAdmissionController != null) {
                try {
                    workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
                } catch (Exception releaseEx) {
                    log.error("Failed to release admission slot after startWorkflow failure for workflow {}: {}",
                            workflow.getId(), releaseEx.getMessage());
                }
            }
            throw e;
        }
    }

    public Page<Workflow> getAllWorkflows(Pageable pageable) {
        return getAllWorkflows(pageable, UserContext.getUserId(), null);
    }

    public Page<Workflow> getAllWorkflows(Pageable pageable, Long userId) {
        return getAllWorkflows(pageable, userId, null);
    }

    public Page<Workflow> getAllWorkflows(Pageable pageable, Long userId, String orgKey) {
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Direction.DESC, "id"),
                PaginationUtils.WORKFLOW_SORT_FIELDS
        );
        if (userId != null) {
            if (enterpriseService != null) {
                var scope = enterpriseService.resolveListScope(userId, orgKey);
                if (scope.filterByOrgs()) {
                    if (scope.orgRefIds().isEmpty()) {
                        return Page.empty(normalized);
                    }
                    return workflowRepository.findByUserIdAndOrgRefIdIn(userId, scope.orgRefIds(), normalized);
                }
            }
            return workflowRepository.findByUserId(userId, normalized);
        } else {
            return workflowRepository.findAll(normalized);
        }
    }

    public Workflow getWorkflow(Long workflowId) {
        return getWorkflow(workflowId, UserContext.getUserId());
    }

    public Workflow getWorkflow(Long workflowId, Long userId) {
        if (userId != null) {
            Workflow wf = workflowRepository.findByIdAndUserId(workflowId, userId)
                    .orElseThrow(() -> new WorkflowNotFoundException(
                            "Workflow not found: " + workflowId
                    ));
            if (enterpriseService != null && wf.getOrgRefId() != null) {
                enterpriseService.verifyOrgAccess(userId, wf.getOrgRefId(), false);
            }
            return wf;
        } else {
            return workflowRepository.findById(workflowId)
                    .orElseThrow(() -> new WorkflowNotFoundException(
                            "Workflow not found: " + workflowId
                    ));
        }
    }

    public Workflow getWorkflowForUpdate(Long workflowId, Long userId) {
        Optional<Workflow> locked = (userId != null)
                ? workflowRepository.findByIdAndUserIdForUpdate(workflowId, userId)
                : workflowRepository.findByIdForUpdate(workflowId);

        if (locked.isPresent()) {
            return locked.get();
        }
        // Fallback to standard lookup (supports unit test environments where only findById is stubbed)
        return getWorkflow(workflowId, userId);
    }

    public List<Workflow> getWorkflowsByStatus(WorkflowStatus status) {
        return getWorkflowsByStatus(status, UserContext.getUserId());
    }

    public List<Workflow> getWorkflowsByStatus(WorkflowStatus status, Long userId) {
        if (userId != null) {
            return workflowRepository.findByUserIdAndStatusOrderByIdDesc(userId, status);
        } else {
            return workflowRepository.findByStatusOrderByIdDesc(status);
        }
    }

    public Page<Workflow> getWorkflowsByStatus(WorkflowStatus status, Pageable pageable) {
        return getWorkflowsByStatus(status, pageable, UserContext.getUserId(), null);
    }

    public Page<Workflow> getWorkflowsByStatus(WorkflowStatus status, Pageable pageable, Long userId) {
        return getWorkflowsByStatus(status, pageable, userId, null);
    }

    public Page<Workflow> getWorkflowsByStatus(WorkflowStatus status, Pageable pageable, Long userId, String orgKey) {
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Direction.DESC, "id"),
                PaginationUtils.WORKFLOW_SORT_FIELDS
        );
        if (userId != null) {
            if (enterpriseService != null) {
                var scope = enterpriseService.resolveListScope(userId, orgKey);
                if (scope.filterByOrgs()) {
                    if (scope.orgRefIds().isEmpty()) {
                        return Page.empty(normalized);
                    }
                    return workflowRepository.findByUserIdAndOrgRefIdInAndStatus(userId, scope.orgRefIds(), status, normalized);
                }
            }
            return workflowRepository.findByUserIdAndStatus(userId, status, normalized);
        } else {
            return workflowRepository.findByStatus(status, normalized);
        }
    }

    public List<WorkflowTask> getWorkflowTasks(Long workflowId) {
        return getWorkflowTasks(workflowId, UserContext.getUserId());
    }

    public List<WorkflowTask> getWorkflowTasks(Long workflowId, Long userId) {
        // Enforce ownership: caller must have access to workflow
        getWorkflow(workflowId, userId);
        return workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(workflowId);
    }

    public Page<WorkflowTask> getWorkflowTasks(Long workflowId, Pageable pageable) {
        return getWorkflowTasks(workflowId, pageable, UserContext.getUserId());
    }

    public Page<WorkflowTask> getWorkflowTasks(Long workflowId, Pageable pageable, Long userId) {
        getWorkflow(workflowId, userId);
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Order.asc("executionOrder"), Sort.Order.asc("id")),
                PaginationUtils.TASK_SORT_FIELDS
        );
        return workflowTaskRepository.findByWorkflowId(workflowId, normalized);
    }

    private void createWorkflowTasks(Workflow workflow) {
        List<WorkflowTask> tasks = List.of(
                WorkflowTask.builder()
                        .name("Validate Payload")
                        .executionOrder(1)
                        .status(TaskStatus.PENDING)
                        .maxRetries(2)
                        .workflow(workflow)
                        .build(),

                WorkflowTask.builder()
                        .name("Generate Report")
                        .executionOrder(2)
                        .status(TaskStatus.PENDING)
                        .maxRetries(3)
                        .workflow(workflow)
                        .build(),

                WorkflowTask.builder()
                        .name("Collect Metrics")
                        .executionOrder(3)
                        .status(TaskStatus.PENDING)
                        .maxRetries(3)
                        .workflow(workflow)
                        .build(),

                WorkflowTask.builder()
                        .name("Analyze Logs")
                        .executionOrder(4)
                        .status(TaskStatus.PENDING)
                        .maxRetries(3)
                        .workflow(workflow)
                        .build(),

                WorkflowTask.builder()
                        .name("Store Results")
                        .executionOrder(5)
                        .status(TaskStatus.PENDING)
                        .maxRetries(3)
                        .workflow(workflow)
                        .build(),

                WorkflowTask.builder()
                        .name("Notify Stakeholders")
                        .executionOrder(6)
                        .status(TaskStatus.PENDING)
                        .maxRetries(3)
                        .workflow(workflow)
                        .build()
        );

        workflowTaskRepository.saveAll(tasks);
    }

    private void validateSecretOwnership(DagValidator.ValidatedDag validatedDag, Long userId) {
        if (secretService == null || validatedDag == null) {
            return;
        }
        for (DagValidator.ValidatedTaskSpec spec : validatedDag.topologicalTasks()) {
            java.util.Set<String> refs = DagValidator.extractSecretReferences(spec.config());
            for (String secretKey : refs) {
                if (userId == null || !secretService.existsForUser(userId, secretKey)) {
                    throw new IllegalArgumentException(
                            "Task '" + spec.taskKey() + "' references unavailable or unowned secret '" + secretKey + "'"
                    );
                }
            }
        }
    }

    private void validateAgentAssignments(DagValidator.ValidatedDag validatedDag, Long userId) {
        if (agentService == null || validatedDag == null) {
            return;
        }
        for (DagValidator.ValidatedTaskSpec spec : validatedDag.topologicalTasks()) {
            if (spec.agentKey() != null && !spec.agentKey().isBlank()) {
                String capKey = extractCapabilityKey(spec.config());
                agentService.validateAgentAssignment(userId, spec.agentKey(), capKey);
            }
        }
    }

    private void validateAgentAssignmentsForTasks(List<TaskExecutionRequest> taskRequests, Long userId) {
        if (agentService == null || taskRequests == null || taskRequests.isEmpty()) {
            return;
        }
        for (TaskExecutionRequest req : taskRequests) {
            if (req.getAgentKey() != null && !req.getAgentKey().isBlank()) {
                String capKey = extractCapabilityKey(req.getConfig());
                agentService.validateAgentAssignment(userId, req.getAgentKey(), capKey);
            }
        }
    }

    private String extractCapabilityKey(Map<String, Object> config) {
        if (config == null) {
            return null;
        }
        Object raw = config.get("capabilityKey");
        return (raw instanceof String s && !s.isBlank()) ? s.trim() : null;
    }

    private void persistValidatedDagTasks(Workflow workflow, DagValidator.ValidatedDag validatedDag) {
        List<WorkflowTask> entities = validatedDag.topologicalTasks().stream()
                .map(spec -> WorkflowTask.builder()
                        .taskKey(spec.taskKey())
                        .name(spec.name())
                        .taskType(spec.taskType())
                        .agentKey(spec.agentKey())
                        .priority(spec.priority())
                        .executionOrder(spec.executionOrder())
                        .dependsOnJson(toJsonSafe(spec.dependsOn()))
                        .configJson(spec.config().isEmpty() ? null : toJsonSafe(spec.config()))
                        .whenJson(spec.when() == null || spec.when().isEmpty() ? null : toJsonSafe(spec.when()))
                        .joinPolicy(spec.joinPolicy())
                        .retryPolicyJson(spec.retryPolicy() == null || spec.retryPolicy().isEmpty() ? null : toJsonSafe(spec.retryPolicy()))
                        .timeoutMs(spec.timeoutMs())
                        .maxRetries(spec.maxRetries())
                        .status(TaskStatus.PENDING)
                        .workflow(workflow)
                        .build())
                .toList();
        workflowTaskRepository.saveAll(entities);

        if (workflowTaskDependencyRepository != null && workflow.getId() != null) {
            List<WorkflowTaskDependency> edges = validatedDag.topologicalTasks().stream()
                    .flatMap(spec -> spec.dependsOn().stream()
                            .map(dep -> WorkflowTaskDependency.builder()
                                    .workflowId(workflow.getId())
                                    .taskKey(spec.taskKey())
                                    .dependsOnTaskKey(dep)
                                    .build()))
                    .toList();
            if (!edges.isEmpty()) {
                workflowTaskDependencyRepository.saveAll(edges);
            }
        }
    }

    private TaskExecutionRequest toTaskExecutionRequest(WorkflowTask task) {
        String key = (task.getTaskKey() != null && !task.getTaskKey().isBlank())
                ? task.getTaskKey()
                : (task.getExecutionOrder() != null ? "task-" + task.getExecutionOrder() : null);
        return TaskExecutionRequest.builder()
                .taskKey(key)
                .name(task.getName())
                .taskType(task.getTaskType() != null ? task.getTaskType() : "NOOP")
                .dependsOn(task.getDependsOnJson() != null ? task.getDependsOn() : null)
                .config(fromConfigJson(task.getConfigJson()))
                .when(task.getWhenJson() != null && !task.getWhenJson().isBlank() ? fromConfigJson(task.getWhenJson()) : null)
                .joinPolicy(task.getJoinPolicy())
                .timeoutMs(task.getTimeoutMs() != null ? task.getTimeoutMs() : DagValidator.DEFAULT_TIMEOUT_MS)
                .executionOrder(task.getExecutionOrder())
                .maxRetries(task.getMaxRetries())
                .retryPolicy(task.getRetryPolicyJson() != null && !task.getRetryPolicyJson().isBlank()
                        ? fromConfigJson(task.getRetryPolicyJson()) : null)
                .priority(normalizeTaskPriority(task.getPriority()))
                .agentKey(task.getAgentKey())
                .build();
    }

    private static String normalizeTaskPriority(String rawPriority) {
        if (rawPriority == null || rawPriority.isBlank()) {
            return DagValidator.DEFAULT_PRIORITY;
        }
        String normalized = rawPriority.trim().toUpperCase(java.util.Locale.ROOT);
        return DagValidator.ALLOWED_PRIORITIES.contains(normalized) ? normalized : DagValidator.DEFAULT_PRIORITY;
    }

    private String toJsonSafe(Object value) {
        try {
            return dagObjectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> fromConfigJson(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return Map.of();
        }
        try {
            return dagObjectMapper.readValue(configJson, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void ensureWorkflowTasksExist(Workflow workflow) {
        List<WorkflowTask> existingTasks =
                workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(
                        workflow.getId()
                );

        if (existingTasks.isEmpty()) {
            createWorkflowTasks(workflow);
        }
    }

    public DashboardSummaryResponse getDashboardSummary() {
        return getDashboardSummary(UserContext.getUserId(), null);
    }

    public DashboardSummaryResponse getDashboardSummary(Long userId) {
        return getDashboardSummary(userId, null);
    }

    public DashboardSummaryResponse getDashboardSummary(Long userId, String orgKey) {
        if (userId == null) {
            throw new UnauthorizedException("Authentication required to view dashboard summary");
        }
        List<Object[]> grouped;
        if (enterpriseService != null) {
            var scope = enterpriseService.resolveListScope(userId, orgKey);
            if (scope.filterByOrgs()) {
                grouped = scope.orgRefIds().isEmpty()
                        ? List.of()
                        : workflowRepository.countGroupedByStatusByUserIdAndOrgRefIdIn(userId, scope.orgRefIds());
            } else {
                grouped = workflowRepository.countGroupedByStatusByUserId(userId);
            }
        } else {
            grouped = workflowRepository.countGroupedByStatusByUserId(userId);
        }

        Map<WorkflowStatus, Long> counts = new EnumMap<>(WorkflowStatus.class);
        long total = 0L;
        if (grouped != null) {
            for (Object[] row : grouped) {
                if (row != null && row.length >= 2 && row[0] instanceof WorkflowStatus status && row[1] instanceof Number num) {
                    long count = num.longValue();
                    counts.put(status, count);
                    total += count;
                }
            }
        }

        return DashboardSummaryResponse.builder()
                .totalWorkflows(total)
                .runningWorkflows(counts.getOrDefault(WorkflowStatus.RUNNING, 0L))
                .pausedWorkflows(counts.getOrDefault(WorkflowStatus.PAUSED, 0L))
                .completedWorkflows(counts.getOrDefault(WorkflowStatus.COMPLETED, 0L))
                .failedWorkflows(counts.getOrDefault(WorkflowStatus.FAILED, 0L))
                .createdWorkflows(counts.getOrDefault(WorkflowStatus.CREATED, 0L))
                .cancelledWorkflows(counts.getOrDefault(WorkflowStatus.CANCELLED, 0L))
                .build();
    }

    public List<WorkflowExecutionResponse> getWorkflowExecutionHistory(Long workflowId) {
        return getWorkflowExecutionHistory(workflowId, UserContext.getUserId());
    }

    public List<WorkflowExecutionResponse> getWorkflowExecutionHistory(Long workflowId, Long userId) {
        getWorkflow(workflowId, userId);

        List<WorkflowExecution> executions = workflowExecutionRepository
                .findByWorkflowIdOrderByStartedAtDesc(workflowId);
        java.util.Map<Long, Long> parentMap = buildParentWorkflowIdMap(executions);
        return executions.stream()
                .map(ex -> toExecutionResponse(ex, parentMap))
                .toList();
    }

    public Page<WorkflowExecutionResponse> getWorkflowExecutionHistory(Long workflowId, Pageable pageable) {
        return getWorkflowExecutionHistory(workflowId, pageable, UserContext.getUserId());
    }

    public Page<WorkflowExecutionResponse> getWorkflowExecutionHistory(Long workflowId, Pageable pageable, Long userId) {
        getWorkflow(workflowId, userId);
        Pageable normalized = PaginationUtils.normalize(
                pageable,
                Sort.by(Sort.Order.desc("startedAt"), Sort.Order.desc("id")),
                PaginationUtils.EXECUTION_SORT_FIELDS
        );

        Page<WorkflowExecution> page = workflowExecutionRepository.findByWorkflowId(workflowId, normalized);
        java.util.Map<Long, Long> parentMap = buildParentWorkflowIdMap(page.getContent());
        return page.map(ex -> toExecutionResponse(ex, parentMap));
    }

    public WorkflowAnalyticsResponse getWorkflowAnalytics(Long workflowId) {
        return getWorkflowAnalytics(workflowId, UserContext.getUserId());
    }

    public WorkflowAnalyticsResponse getWorkflowAnalytics(Long workflowId, Long userId) {
        Workflow workflow = getWorkflow(workflowId, userId);

        List<WorkflowExecution> executions =
                workflowExecutionRepository.findByWorkflowIdOrderByStartedAtDesc(workflowId);

        if (executions.isEmpty()) {
            return WorkflowAnalyticsResponse.builder()
                    .workflowId(workflow.getId())
                    .workflowName(workflow.getName())
                    .build();
        }

        long total = executions.size();

        long successful = executions.stream()
                .filter(e -> e.getStatus() == WorkflowStatus.COMPLETED)
                .count();

        long failed = executions.stream()
                .filter(e -> e.getStatus() == WorkflowStatus.FAILED)
                .count();

        double successRate = (successful * 100.0) / total;

        List<Long> durations = executions.stream()
                .map(WorkflowExecution::getDurationMs)
                .filter(Objects::nonNull)
                .toList();

        long averageDuration = (long) durations.stream()
                .mapToLong(Long::longValue)
                .average()
                .orElse(0);

        long fastest = durations.stream()
                .mapToLong(Long::longValue)
                .min()
                .orElse(0);

        long slowest = durations.stream()
                .mapToLong(Long::longValue)
                .max()
                .orElse(0);

        return WorkflowAnalyticsResponse.builder()
                .workflowId(workflow.getId())
                .workflowName(workflow.getName())
                .totalExecutions(total)
                .successfulExecutions(successful)
                .failedExecutions(failed)
                .successRate(successRate)
                .averageDurationMs(averageDuration)
                .fastestExecutionMs(fastest)
                .slowestExecutionMs(slowest)
                .build();
    }

    @Transactional
    public Workflow cancelWorkflow(Long workflowId) {
        return cancelWorkflow(workflowId, UserContext.getUserId());
    }

    @Transactional
    public Workflow cancelWorkflow(Long workflowId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);

        // Idempotent cancellation: If already cancelled, return safely without side-effects
        if (workflow.getStatus() == WorkflowStatus.CANCELLED) {
            log.info("Workflow {} is already CANCELLED. Returning idempotently.", workflow.getId());
            return workflow;
        }

        if (workflow.getStatus() == WorkflowStatus.COMPLETED) {
            throw new IllegalStateException("Cannot cancel workflow: workflow is in terminal state COMPLETED");
        }
        if (workflow.getStatus() == WorkflowStatus.FAILED) {
            throw new IllegalStateException("Cannot cancel workflow: workflow is in terminal state FAILED");
        }

        WorkflowStateValidator.validateTransition(workflow.getStatus(), WorkflowStatus.CANCELLED, "cancel");

        workflow.setStatus(WorkflowStatus.CANCELLED);
        workflow.setCompletedAt(System.currentTimeMillis());
        if (Boolean.TRUE.equals(workflow.getScheduled())) {
            workflow.setScheduled(false);
        }

        Workflow updatedWorkflow = workflowRepository.save(workflow);

        if (workflowAdmissionController != null) {
            workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
        }

        Optional<WorkflowExecution> executionOptional = workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(workflowId);
        Long activeExecutionId = executionOptional.map(WorkflowExecution::getId).orElse(null);
        long effectiveGeneration = executionOptional
                .map(WorkflowExecution::getExecutionGeneration)
                .filter(g -> g != null && g > 0L)
                .orElse(1L);
        String cancelEventId = UUID.randomUUID().toString();
        syncMissionLifecycle(updatedWorkflow.getId(), WorkflowStatus.CANCELLED, effectiveGeneration,
                "Workflow cancelled", cancelEventId);

        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                updatedWorkflow.getId(), activeExecutionId, effectiveGeneration, "CANCELLED", cancelEventId)) {
            dispatchWorkflowCancelled(
                    WorkflowCancelledEvent.builder()
                            .workflowId(workflow.getId())
                            .executionId(activeExecutionId)
                            .workflowName(workflow.getName())
                            .eventId(cancelEventId)
                            .generation(effectiveGeneration)
                            .build()
            );

            if (executionOptional.isPresent()) {
                WorkflowExecution execution = executionOptional.get();

                execution.setStatus(WorkflowStatus.CANCELLED);

                long completedTime = System.currentTimeMillis();

                execution.setCompletedAt(completedTime);

                if (execution.getStartedAt() != null) {
                    execution.setDurationMs(completedTime - execution.getStartedAt());
                }

                workflowExecutionRepository.save(execution);
            }

            WorkflowExecutionEvent event = WorkflowExecutionEvent.builder()
                    .workflowId(updatedWorkflow.getId())
                    .executionId(activeExecutionId)
                    .workflowName(updatedWorkflow.getName())
                    .status(updatedWorkflow.getStatus().name())
                    .userId(updatedWorkflow.getUserId())
                    .build();

            workflowEventPublisher.publishWorkflowUpdate(event);

            recordLifecycleEvent(
                    updatedWorkflow.getId(), activeExecutionId, effectiveGeneration, cancelEventId,
                    "WORKFLOW_CANCELLED", "CONTROL", "USER",
                    null, WorkflowStatus.CANCELLED.name(), "CANCELLED",
                    null, null,
                    "Workflow cancellation requested and applied",
                    null
            );

            if (workflowMetrics != null) {
                workflowMetrics.recordWorkflowCancelled();
            }

            log.info("Workflow {} cancelled.", updatedWorkflow.getName());
        }

        return updatedWorkflow;
    }

    @Transactional
    public Workflow pauseWorkflow(Long workflowId) {
        return pauseWorkflow(workflowId, UserContext.getUserId());
    }

    @Transactional
    public Workflow pauseWorkflow(Long workflowId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);

        if (workflow.getStatus() != WorkflowStatus.RUNNING) {
            if (workflow.getStatus() == WorkflowStatus.PAUSED) {
                throw new IllegalStateException("Cannot pause workflow: workflow is already PAUSED");
            } else if (workflow.getStatus() == WorkflowStatus.CREATED) {
                throw new IllegalStateException("Cannot pause workflow: workflow is in CREATED state");
            } else {
                throw new IllegalStateException("Cannot pause workflow: workflow is in terminal state " + workflow.getStatus());
            }
        }

        WorkflowStateValidator.validateTransition(workflow.getStatus(), WorkflowStatus.PAUSED, "pause");

        workflow.setStatus(WorkflowStatus.PAUSED);

        Workflow updatedWorkflow = workflowRepository.save(workflow);

        if (workflowAdmissionController != null) {
            workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
        }

        Optional<WorkflowExecution> executionOptional =
                workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(workflowId);
        Long activeExecutionId = executionOptional.map(WorkflowExecution::getId).orElse(null);
        long effectiveGeneration = executionOptional
                .map(WorkflowExecution::getExecutionGeneration)
                .filter(g -> g != null && g > 0L)
                .orElse(1L);
        String pauseEventId = UUID.randomUUID().toString();
        syncMissionLifecycle(updatedWorkflow.getId(), WorkflowStatus.PAUSED, effectiveGeneration,
                "Workflow paused", pauseEventId);
        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                updatedWorkflow.getId(), activeExecutionId, effectiveGeneration, "RUNNING->PAUSED", pauseEventId)) {
            dispatchWorkflowPaused(
                    WorkflowPausedEvent.builder()
                            .workflowId(updatedWorkflow.getId())
                            .executionId(activeExecutionId)
                            .workflowName(updatedWorkflow.getName())
                            .eventId(pauseEventId)
                            .generation(effectiveGeneration)
                            .build()
            );

            WorkflowExecutionEvent event = WorkflowExecutionEvent.builder()
                    .workflowId(updatedWorkflow.getId())
                    .executionId(activeExecutionId)
                    .workflowName(updatedWorkflow.getName())
                    .status(updatedWorkflow.getStatus().name())
                    .userId(updatedWorkflow.getUserId())
                    .build();

            workflowEventPublisher.publishWorkflowUpdate(event);

            recordLifecycleEvent(
                    updatedWorkflow.getId(), activeExecutionId, effectiveGeneration, pauseEventId,
                    "WORKFLOW_PAUSE_REQUESTED", "CONTROL", "USER",
                    WorkflowStatus.RUNNING.name(), WorkflowStatus.PAUSED.name(), "WARNING",
                    null, null,
                    "Workflow pause requested",
                    null
            );

            log.info(
                    "Workflow {} paused.",
                    updatedWorkflow.getName()
            );
        }

        return updatedWorkflow;
    }

    @Transactional
    public Workflow resumeWorkflow(Long workflowId) {
        return resumeWorkflow(workflowId, UserContext.getUserId());
    }

    @Transactional
    public Workflow resumeWorkflow(Long workflowId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);

        if (workflow.getStatus() != WorkflowStatus.PAUSED) {
            if (workflow.getStatus() == WorkflowStatus.RUNNING) {
                throw new IllegalStateException("Cannot resume workflow: workflow is already RUNNING");
            } else if (workflow.getStatus() == WorkflowStatus.CREATED) {
                throw new IllegalStateException("Cannot resume workflow: workflow is in CREATED state. Use start instead.");
            } else if (workflow.getStatus() == WorkflowStatus.FAILED) {
                throw new IllegalStateException("Cannot resume workflow: workflow is in terminal state FAILED. Use retry instead.");
            } else {
                throw new IllegalStateException("Cannot resume workflow: workflow is in terminal state " + workflow.getStatus());
            }
        }

        WorkflowStateValidator.validateTransition(workflow.getStatus(), WorkflowStatus.RUNNING, "resume");

        WorkflowExecution execution =
                workflowExecutionRepository
                        .findFirstByWorkflowIdOrderByStartedAtDesc(workflowId)
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "Execution record not found for workflow"
                                )
                        );

        List<WorkflowTask> workflowTasks = loadTasksForExecution(workflow, execution.getId());

        boolean isDagWorkflow = workflowTasks.stream()
                .anyMatch(t -> t.getDependsOnJson() != null);

        List<TaskExecutionRequest> tasksToDispatch;
        List<String> completedTaskKeys = null;
        int remainingIncompleteCount;

        if (isDagWorkflow) {
            List<WorkflowTask> incompleteTasks = workflowTasks.stream()
                    .filter(task -> task.getStatus() != TaskStatus.COMPLETED
                            && task.getStatus() != TaskStatus.SKIPPED)
                    .toList();

            if (incompleteTasks.isEmpty()) {
                throw new IllegalStateException(
                        "No remaining tasks to resume for workflow " + workflowId
                );
            }

            completedTaskKeys = workflowTasks.stream()
                    .filter(task -> task.getStatus() == TaskStatus.COMPLETED)
                    .map(task -> (task.getTaskKey() != null && !task.getTaskKey().isBlank())
                            ? task.getTaskKey()
                            : (task.getExecutionOrder() != null ? "task-" + task.getExecutionOrder() : null))
                    .filter(Objects::nonNull)
                    .toList();

            // Publish the FULL DAG graph so execution-service reconstructs all dependency edges
            // and hydrates upstream outputs from durable COMPLETED checkpoints.
            tasksToDispatch = workflowTasks.stream()
                    .map(this::toTaskExecutionRequest)
                    .toList();
            remainingIncompleteCount = incompleteTasks.size();
        } else {
            Integer lastCompletedOrder = execution.getLastCompletedExecutionOrder();
            final int resumeFromOrder = lastCompletedOrder == null ? 0 : lastCompletedOrder;

            tasksToDispatch = workflowTasks.stream()
                    .filter(task -> task.getStatus() != TaskStatus.COMPLETED
                            && (task.getExecutionOrder() == null || task.getExecutionOrder() > resumeFromOrder))
                    .map(this::toTaskExecutionRequest)
                    .toList();

            if (tasksToDispatch.isEmpty()) {
                throw new IllegalStateException(
                        "No remaining tasks to resume for workflow " + workflowId
                );
            }
            remainingIncompleteCount = tasksToDispatch.size();
        }

        long nextExecutionGeneration = (execution.getExecutionGeneration() != null
                ? execution.getExecutionGeneration()
                : 1L) + 1L;

        if (workflowAdmissionController != null) {
            workflowAdmissionController.tryAdmit(workflow.getId(), workflow.getUserId());
        }

        try {
            workflow.setStatus(WorkflowStatus.RUNNING);

            Workflow updatedWorkflow =
                    workflowRepository.save(workflow);

            execution.setStatus(WorkflowStatus.RUNNING);
            execution.setExecutionGeneration(nextExecutionGeneration);

            workflowExecutionRepository.save(execution);
            String resumeEventId = UUID.randomUUID().toString();
            String execRequestEventId = UUID.randomUUID().toString();
            syncMissionLifecycle(updatedWorkflow.getId(), WorkflowStatus.RUNNING, nextExecutionGeneration,
                    "Workflow resumed", resumeEventId);

            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    updatedWorkflow.getId(), execution.getId(), nextExecutionGeneration, "PAUSED->RUNNING", resumeEventId)) {
                dispatchWorkflowResumed(
                        WorkflowResumedEvent.builder()
                                .workflowId(updatedWorkflow.getId())
                                .executionId(execution.getId())
                                .workflowName(updatedWorkflow.getName())
                                .eventId(resumeEventId)
                                .generation(nextExecutionGeneration)
                                .build()
                );
            }

            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    updatedWorkflow.getId(), execution.getId(), nextExecutionGeneration, "PAUSED->RUNNING", execRequestEventId)) {
                com.orynx.orchestrator.workflow.version.WorkflowVersion pinnedVersion =
                        resolveVersionByIdOrNumber(updatedWorkflow.getId(), execution.getVersionId(), execution.getVersionNumber());
                List<TaskExecutionRequest> pinnedTasks = isDagWorkflow && pinnedVersion != null
                        ? resolveTaskRequestsFromVersionOrDb(pinnedVersion, workflowId)
                        : tasksToDispatch;
                dispatchExecutionRequest(
                        WorkflowExecutionRequestEvent.builder()
                                .workflowId(updatedWorkflow.getId())
                                .workflowName(pinnedVersion != null ? pinnedVersion.getName() : updatedWorkflow.getName())
                                .userId(updatedWorkflow.getUserId())
                                .tasks(pinnedTasks)
                                .eventId(execRequestEventId)
                                .executionId(execution.getId())
                                .resume(true)
                                .executionMode("RESUME")
                                .completedTaskKeys(completedTaskKeys)
                                .generation(nextExecutionGeneration)
                                .versionId(execution.getVersionId())
                                .versionNumber(execution.getVersionNumber())
                                .build()
                );

                WorkflowExecutionEvent event = WorkflowExecutionEvent.builder()
                        .workflowId(updatedWorkflow.getId())
                        .workflowName(updatedWorkflow.getName())
                        .status(updatedWorkflow.getStatus().name())
                        .userId(updatedWorkflow.getUserId())
                        .generation(nextExecutionGeneration)
                        .build();

                workflowEventPublisher.publishWorkflowUpdate(event);

                recordLifecycleEvent(
                        updatedWorkflow.getId(), execution.getId(), nextExecutionGeneration, resumeEventId,
                        "WORKFLOW_RESUMED", "CONTROL", "USER",
                        WorkflowStatus.PAUSED.name(), WorkflowStatus.RUNNING.name(), "INFO",
                        null, null,
                        "Workflow resumed with " + remainingIncompleteCount + " remaining tasks",
                        java.util.Map.of("remainingTasks", remainingIncompleteCount, "dag", isDagWorkflow)
                );

                log.info(
                        "Workflow {} resumed (dag={}). Remaining incomplete tasks: {}",
                        updatedWorkflow.getName(),
                        isDagWorkflow,
                        remainingIncompleteCount
                );
            }

            return updatedWorkflow;
        } catch (Exception e) {
            if (workflowAdmissionController != null) {
                try {
                    workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
                } catch (Exception releaseEx) {
                    log.error("Failed to release admission slot after resumeWorkflow failure for workflow {}: {}",
                            workflow.getId(), releaseEx.getMessage());
                }
            }
            throw e;
        }
    }

    @Transactional
    public Workflow retryWorkflow(Long workflowId) {
        return retryWorkflow(workflowId, UserContext.getUserId());
    }

    @Transactional
    public Workflow retryWorkflow(Long workflowId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);

        if (workflow.getStatus() != WorkflowStatus.FAILED) {
            if (workflow.getStatus() == WorkflowStatus.RUNNING) {
                throw new IllegalStateException("Cannot retry workflow: workflow is already RUNNING");
            } else if (workflow.getStatus() == WorkflowStatus.PAUSED) {
                throw new IllegalStateException("Cannot retry workflow: workflow is PAUSED. Use resume instead.");
            } else if (workflow.getStatus() == WorkflowStatus.CREATED) {
                throw new IllegalStateException("Cannot retry workflow: workflow is in CREATED state. Use start instead.");
            } else {
                throw new IllegalStateException("Cannot retry workflow: workflow is in terminal state " + workflow.getStatus());
            }
        }

        WorkflowStateValidator.validateTransition(workflow.getStatus(), WorkflowStatus.RUNNING, "retry");

        List<WorkflowTask> preCheckWorkflowTasks =
                workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(workflowId);
        Optional<WorkflowExecution> priorExecutionOpt =
                workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDescIdDesc(workflowId)
                        .or(() -> workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(workflowId));
        com.orynx.orchestrator.workflow.version.WorkflowVersion pinnedVersion = priorExecutionOpt
                .map(prior -> resolveVersionByIdOrNumber(workflowId, prior.getVersionId(), prior.getVersionNumber()))
                .orElseGet(() -> resolveVersionForStart(workflow, null));
        List<TaskExecutionRequest> taskRequests = pinnedVersion != null
                ? resolveTaskRequestsFromVersionOrDb(pinnedVersion, workflowId)
                : preCheckWorkflowTasks.stream().map(this::toTaskExecutionRequest).toList();
        validateAgentAssignmentsForTasks(taskRequests, workflow.getUserId());

        if (workflowAdmissionController != null) {
            workflowAdmissionController.tryAdmit(workflow.getId(), workflow.getUserId());
        }

        try {
            long retryStartedAt = System.currentTimeMillis();
            workflow.setStatus(WorkflowStatus.RUNNING);
            workflow.setStartedAt(retryStartedAt);
            workflow.setCompletedAt(null);

            Workflow updatedWorkflow =
                    workflowRepository.save(workflow);

            List<WorkflowTask> workflowTasks = preCheckWorkflowTasks;

            workflowTasks.forEach(task -> {
                task.setStatus(TaskStatus.PENDING);
                task.setStartedAt(null);
                task.setCompletedAt(null);
                task.setRetryCount(0);
                task.setOutputJson(null);
                task.setErrorMessage(null);
            });

            workflowTaskRepository.saveAll(workflowTasks);

            long nextExecutionGeneration = priorExecutionOpt
                    .map(WorkflowExecution::getExecutionGeneration)
                    .filter(Objects::nonNull)
                    .orElse(1L) + 1L;

            if (pinnedVersion != null) {
                replaceWorkflowTasksFromDefinition(updatedWorkflow, taskRequests);
            }

            Long pinnedVersionId = pinnedVersion != null
                    ? pinnedVersion.getId()
                    : priorExecutionOpt.map(WorkflowExecution::getVersionId).orElse(updatedWorkflow.getCurrentVersionId());
            Integer pinnedVersionNumber = pinnedVersion != null
                    ? pinnedVersion.getVersionNumber()
                    : priorExecutionOpt.map(WorkflowExecution::getVersionNumber).orElse(updatedWorkflow.getCurrentVersion());

            WorkflowExecution execution =
                    WorkflowExecution.builder()
                            .workflow(updatedWorkflow)
                            .status(WorkflowStatus.RUNNING)
                            .startedAt(retryStartedAt)
                            .lastCompletedExecutionOrder(null)
                            .executionGeneration(nextExecutionGeneration)
                            .versionId(pinnedVersionId)
                            .versionNumber(pinnedVersionNumber)
                            .build();

            WorkflowExecution savedExecution = workflowExecutionRepository.save(execution);
            if (savedExecution == null) {
                savedExecution = execution;
            }
            persistExecutionTasks(savedExecution.getId(), updatedWorkflow.getId(), taskRequests);
            String retryEventId = UUID.randomUUID().toString();

            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    updatedWorkflow.getId(), savedExecution.getId(), nextExecutionGeneration, "FAILED->RUNNING", retryEventId)) {
                dispatchExecutionRequest(
                        WorkflowExecutionRequestEvent.builder()
                                .workflowId(updatedWorkflow.getId())
                                .workflowName(pinnedVersion != null ? pinnedVersion.getName() : updatedWorkflow.getName())
                                .userId(updatedWorkflow.getUserId())
                                .tasks(taskRequests)
                                .eventId(retryEventId)
                                .executionId(savedExecution.getId())
                                .resume(false)
                                .executionMode("RETRY")
                                .generation(nextExecutionGeneration)
                                .versionId(pinnedVersionId)
                                .versionNumber(pinnedVersionNumber)
                                .build()
                );

                WorkflowExecutionEvent event = WorkflowExecutionEvent.builder()
                        .workflowId(updatedWorkflow.getId())
                        .workflowName(updatedWorkflow.getName())
                        .status(updatedWorkflow.getStatus().name())
                        .userId(updatedWorkflow.getUserId())
                        .generation(nextExecutionGeneration)
                        .build();

                workflowEventPublisher.publishWorkflowUpdate(event);

                recordLifecycleEvent(
                        updatedWorkflow.getId(), savedExecution.getId(), nextExecutionGeneration, retryEventId,
                        "WORKFLOW_RETRIED", "CONTROL", "USER",
                        WorkflowStatus.FAILED.name(), WorkflowStatus.RUNNING.name(), "RETRY",
                        null, null,
                        "Failed workflow retried with " + taskRequests.size() + " tasks",
                        java.util.Map.of("taskCount", taskRequests.size())
                );
                recordLifecycleEvent(
                        updatedWorkflow.getId(), savedExecution.getId(), nextExecutionGeneration, null,
                        "EXECUTION_ATTEMPT_STARTED", "EXECUTION", "SYSTEM",
                        null, WorkflowStatus.RUNNING.name(), "INFO",
                        null, retryEventId,
                        "Retry execution attempt #" + savedExecution.getId() + " dispatched",
                        java.util.Map.of("executionMode", "RETRY")
                );

                if (workflowMetrics != null) {
                    workflowMetrics.recordWorkflowRetried();
                    workflowMetrics.recordWorkflowStarted();
                }

                log.info(
                        "Workflow {} retry started with {} tasks",
                        updatedWorkflow.getName(),
                        taskRequests.size()
                );
            }

            return updatedWorkflow;
        } catch (Exception e) {
            if (workflowAdmissionController != null) {
                try {
                    workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
                } catch (Exception releaseEx) {
                    log.error("Failed to release admission slot after retryWorkflow failure for workflow {}: {}",
                            workflow.getId(), releaseEx.getMessage());
                }
            }
            throw e;
        }
    }

    @Transactional
    public com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse updateWorkflow(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest request
    ) {
        return updateWorkflow(workflowId, request, UserContext.getUserId());
    }

    @Transactional
    public com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse updateWorkflow(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest request,
            Long userId
    ) {
        if (workflowVersionRepository == null) {
            throw new IllegalStateException("WorkflowVersionRepository is not configured");
        }
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);
        if (enterpriseService != null && workflow.getOrgRefId() != null) {
            enterpriseService.verifyOrgAccess(userId, workflow.getOrgRefId(), true);
        }

        int currentVersion = workflow.getCurrentVersion() != null ? workflow.getCurrentVersion() : 1;
        if (!Objects.equals(request.getExpectedVersion(), currentVersion)) {
            throw new com.orynx.orchestrator.common.exception.WorkflowVersionConflictException(
                    "Workflow " + workflowId + " version conflict: expected version "
                            + request.getExpectedVersion() + " but current version is " + currentVersion
            );
        }

        if (request.getTasks() == null || request.getTasks().isEmpty()) {
            throw new IllegalArgumentException("Workflow update must contain at least one task");
        }

        DagValidator.ValidatedDag validatedDag = dagValidator.validateAndNormalize(request.getTasks());
        validateSecretOwnership(validatedDag, userId);
        validateAgentAssignments(validatedDag, userId);

        Workflow dependsOn = null;
        if (request.getDependsOnWorkflowId() != null) {
            if (Objects.equals(request.getDependsOnWorkflowId(), workflowId)) {
                throw new IllegalArgumentException("Workflow cannot depend on itself");
            }
            dependsOn = getWorkflow(request.getDependsOnWorkflowId(), userId);
            if (workflow.getOrgRefId() != null && dependsOn.getOrgRefId() != null
                    && !Objects.equals(workflow.getOrgRefId(), dependsOn.getOrgRefId())) {
                throw new UnauthorizedException("Cross-organization workflow dependency is denied");
            }
            validateNoDependencyCycle(workflowId, dependsOn);
        }
        if (Boolean.TRUE.equals(request.getAutoTriggerOnDependency()) && dependsOn == null) {
            throw new IllegalArgumentException("autoTriggerOnDependency requires dependsOnWorkflowId");
        }

        int nextVersion = currentVersion + 1;
        List<TaskExecutionRequest> canonicalTasks = validatedDag.topologicalTasks().stream()
                .map(spec -> TaskExecutionRequest.builder()
                        .taskKey(spec.taskKey())
                        .name(spec.name())
                        .taskType(spec.taskType())
                        .dependsOn(spec.dependsOn())
                        .config(spec.config() != null ? spec.config() : Map.of())
                        .when(spec.when())
                        .joinPolicy(spec.joinPolicy())
                        .timeoutMs(spec.timeoutMs())
                        .executionOrder(spec.executionOrder())
                        .maxRetries(spec.maxRetries())
                        .retryPolicy(spec.retryPolicy())
                        .priority(spec.priority())
                        .agentKey(spec.agentKey())
                        .build())
                .toList();

        Boolean resolvedAutoTrigger = dependsOn == null
                ? Boolean.FALSE
                : (request.getAutoTriggerOnDependency() != null
                        ? Boolean.TRUE.equals(request.getAutoTriggerOnDependency())
                        : Boolean.TRUE.equals(workflow.getAutoTriggerOnDependency()));

        com.orynx.orchestrator.workflow.version.WorkflowVersion savedVersion = persistNewVersion(
                workflow,
                nextVersion,
                request.getName().trim(),
                request.getGoal().trim(),
                request.getScheduledAt(),
                dependsOn != null ? dependsOn.getId() : null,
                resolvedAutoTrigger,
                canonicalTasks,
                userId
        );

        workflow.setName(request.getName().trim());
        workflow.setGoal(request.getGoal().trim());
        workflow.setScheduledAt(request.getScheduledAt());
        if (workflow.getStatus() == WorkflowStatus.CREATED) {
            workflow.setScheduled(request.getScheduledAt() != null);
        }
        workflow.setDependsOnWorkflow(dependsOn);
        workflow.setAutoTriggerOnDependency(resolvedAutoTrigger);
        workflow.setCurrentVersion(nextVersion);
        workflow.setCurrentVersionId(savedVersion.getId());
        workflowRepository.save(workflow);

        // Only mutate workflow_tasks when workflow has not yet started; in-flight/historical tasks remain untouched.
        if (workflow.getStatus() == WorkflowStatus.CREATED) {
            replaceWorkflowTasksFromValidatedDag(workflow, validatedDag);
        }

        recordLifecycleEvent(
                workflow.getId(), null, null, null,
                "WORKFLOW_VERSION_CREATED", "WORKFLOW", "USER",
                "v" + currentVersion, "v" + nextVersion, "SUCCESS",
                null, null,
                "Saved workflow version v" + nextVersion + " (" + canonicalTasks.size() + " tasks)",
                Map.of("versionNumber", nextVersion, "versionId", savedVersion.getId(), "taskCount", canonicalTasks.size())
        );

        return toVersionDetailResponse(savedVersion, workflow.getCurrentVersion());
    }

    public List<com.orynx.orchestrator.workflow.dto.WorkflowVersionSummaryResponse> getWorkflowVersions(Long workflowId) {
        return getWorkflowVersions(workflowId, UserContext.getUserId());
    }

    public List<com.orynx.orchestrator.workflow.dto.WorkflowVersionSummaryResponse> getWorkflowVersions(Long workflowId, Long userId) {
        Workflow workflow = getWorkflow(workflowId, userId);
        if (workflowVersionRepository == null) {
            return List.of();
        }
        int currentVersion = workflow.getCurrentVersion() != null ? workflow.getCurrentVersion() : 1;
        return workflowVersionRepository.findByWorkflowIdOrderByVersionNumberDesc(workflowId).stream()
                .map(v -> {
                    com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition def = parseDefinitionJson(v.getDefinitionJson());
                    int taskCount = (def != null && def.getTasks() != null) ? def.getTasks().size() : 0;
                    return com.orynx.orchestrator.workflow.dto.WorkflowVersionSummaryResponse.builder()
                            .id(v.getId())
                            .workflowId(workflowId)
                            .versionNumber(v.getVersionNumber())
                            .name(v.getName())
                            .goal(v.getGoal())
                            .taskCount(taskCount)
                            .createdAt(v.getCreatedAt())
                            .createdByUserId(v.getCreatedByUserId())
                            .current(Objects.equals(v.getVersionNumber(), currentVersion))
                            .build();
                })
                .toList();
    }

    public com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse getWorkflowVersion(
            Long workflowId,
            Integer versionNumber
    ) {
        return getWorkflowVersion(workflowId, versionNumber, UserContext.getUserId());
    }

    public com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse getWorkflowVersion(
            Long workflowId,
            Integer versionNumber,
            Long userId
    ) {
        Workflow workflow = getWorkflow(workflowId, userId);
        if (workflowVersionRepository == null) {
            throw new WorkflowNotFoundException("Workflow version not found: " + versionNumber);
        }
        com.orynx.orchestrator.workflow.version.WorkflowVersion version = workflowVersionRepository
                .findByWorkflowIdAndVersionNumber(workflowId, versionNumber)
                .orElseThrow(() -> new WorkflowNotFoundException(
                        "Workflow " + workflowId + " version " + versionNumber + " not found"
                ));
        return toVersionDetailResponse(version, workflow.getCurrentVersion());
    }

    public WorkflowExecutionResponse startExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request
    ) {
        return startExecution(workflowId, request, UserContext.getUserId(), false, null);
    }

    public WorkflowExecutionResponse startExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId
    ) {
        return startExecution(workflowId, request, userId, false, null);
    }

    public WorkflowExecutionResponse startExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            boolean forbidOverlap
    ) {
        return startExecution(workflowId, request, userId, forbidOverlap, null);
    }

    public WorkflowExecutionResponse startExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            boolean forbidOverlap,
            String idempotencyKey
    ) {
        return startExecutionInternal(workflowId, request, userId, forbidOverlap, idempotencyKey, false, null, null, 0);
    }

    public WorkflowExecutionResponse startChainedExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            String idempotencyKey,
            Long parentExecutionId,
            int chainDepth
    ) {
        return startExecutionInternal(
                workflowId,
                request,
                userId,
                false,
                idempotencyKey,
                true,
                parentExecutionId,
                "WORKFLOW_CHAIN",
                chainDepth
        );
    }

    /**
     * Starts a workflow execution with explicit trigger provenance.
     * Used by schedule, webhook, and form triggers for consistent provenance tracking.
     *
     * @param workflowId workflow to execute
     * @param request execution request (input, version)
     * @param userId executing user
     * @param forbidOverlap whether to forbid overlapping executions
     * @param idempotencyKey unique key for idempotent replay
     * @param triggerSource canonical trigger source: MANUAL, SCHEDULE, WEBHOOK, FORM_SUBMISSION, WORKFLOW_CHAIN
     * @return execution response
     */
    public WorkflowExecutionResponse startTriggeredExecution(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            boolean forbidOverlap,
            String idempotencyKey,
            String triggerSource
    ) {
        return startExecutionInternal(
                workflowId,
                request,
                userId,
                forbidOverlap,
                idempotencyKey,
                false,
                null,
                triggerSource,
                0
        );
    }

    private WorkflowExecutionResponse startExecutionInternal(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            boolean forbidOverlap,
            String idempotencyKey,
            boolean bypassDependencyStatusGate,
            Long parentExecutionId,
            String triggerSource,
            int chainDepth
    ) {
        String normalizedKey = com.orynx.orchestrator.execution.ExecutionIdempotencyKeyValidator
                .normalizeAndValidate(idempotencyKey);
        try {
            return executeInTransaction(() ->
                    startExecutionTransactional(
                            workflowId,
                            request,
                            userId,
                            forbidOverlap,
                            normalizedKey,
                            bypassDependencyStatusGate,
                            parentExecutionId,
                            triggerSource,
                            chainDepth
                    )
            );
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            if (normalizedKey != null) {
                Optional<WorkflowExecution> existing = findExistingExecutionByIdempotencyKeyInNewTx(
                        workflowId, userId, normalizedKey
                );
                if (existing.isPresent()) {
                    return toExecutionResponse(existing.get());
                }
            }
            throw ex;
        }
    }

    private WorkflowExecutionResponse startExecutionTransactional(
            Long workflowId,
            com.orynx.orchestrator.workflow.dto.StartWorkflowExecutionRequest request,
            Long userId,
            boolean forbidOverlap,
            String normalizedKey,
            boolean bypassDependencyStatusGate,
            Long parentExecutionId,
            String triggerSource,
            int chainDepth
    ) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);

        if (normalizedKey != null) {
            // Execution user_id is stamped from workflow.user_id, which is nullable for legacy
            // rows. The V15 unique index excludes NULL-user rows, so branch explicitly instead
            // of relying on provider-specific equality-with-null handling.
            Optional<WorkflowExecution> existingOpt = workflow.getUserId() != null
                    ? workflowExecutionRepository.findByWorkflowIdAndUserIdAndIdempotencyKey(
                            workflowId, workflow.getUserId(), normalizedKey
                    )
                    : workflowExecutionRepository.findByWorkflowIdAndIdempotencyKey(
                            workflowId, normalizedKey
                    );
            if (existingOpt != null && existingOpt.isPresent()) {
                return toExecutionResponse(existingOpt.get());
            }
        }

        int maxConcurrent = workflow.getMaxConcurrentExecutions() != null
                ? workflow.getMaxConcurrentExecutions()
                : defaultMaxConcurrentExecutions;
        long activeCount = workflowExecutionRepository.countByWorkflowIdAndStatusIn(
                workflowId, List.of(WorkflowStatus.RUNNING, WorkflowStatus.PAUSED)
        );
        if (forbidOverlap && activeCount > 0) {
            throw new IllegalStateException(String.format(
                    "Cannot start execution: concurrent execution forbidden while active execution exists for workflow %d",
                    workflowId
            ));
        }
        if (activeCount >= maxConcurrent) {
            throw new IllegalStateException(String.format(
                    "Cannot start new execution: workflow %d reached maxConcurrentExecutions (%d)",
                    workflowId, maxConcurrent
            ));
        }

        String inputJson = com.orynx.orchestrator.execution.ExecutionInputValidator
                .validateAndSerialize(request != null ? request.getInput() : null);

        if (!bypassDependencyStatusGate && workflow.getDependsOnWorkflow() != null) {
            Workflow dependency = workflow.getDependsOnWorkflow();
            if (dependency.getStatus() != WorkflowStatus.COMPLETED) {
                throw new IllegalStateException(String.format(
                        "Cannot start workflow: dependent workflow %d is not COMPLETED (current status: %s)",
                        dependency.getId(), dependency.getStatus()
                ));
            }
        }

        Integer requestedVersion = request != null ? request.getVersionNumber() : null;
        com.orynx.orchestrator.workflow.version.WorkflowVersion pinnedVersion =
                resolveVersionForStart(workflow, requestedVersion);

        boolean admittedByThisCall = false;
        if (workflowAdmissionController != null && activeCount == 0) {
            workflowAdmissionController.tryAdmit(workflow.getId(), workflow.getUserId());
            admittedByThisCall = true;
        }

        try {
            long startedAt = System.currentTimeMillis();
            boolean wasCreated = workflow.getStatus() == WorkflowStatus.CREATED;
            WorkflowStatus previousStatus = workflow.getStatus();

            List<TaskExecutionRequest> taskRequests = resolveTaskRequestsFromVersionOrDb(pinnedVersion, workflow.getId());
            validateAgentAssignmentsForTasks(taskRequests, workflow.getUserId());
            if (activeCount == 0 && pinnedVersion != null && (!wasCreated || requestedVersion != null)) {
                replaceWorkflowTasksFromDefinition(workflow, taskRequests);
            }

            workflow.setStatus(WorkflowStatus.RUNNING);
            workflow.setStartedAt(startedAt);
            workflow.setCompletedAt(null);
            if (Boolean.TRUE.equals(workflow.getScheduled())) {
                workflow.setScheduled(false);
            }
            Workflow updatedWorkflow = workflowRepository.save(workflow);
            syncMissionLifecycle(updatedWorkflow.getId(), WorkflowStatus.RUNNING, null, "Workflow started", null);

            Optional<WorkflowExecution> priorExecutionOpt =
                    workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDescIdDesc(workflowId)
                            .or(() -> workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(workflowId));
            long nextExecutionGeneration = priorExecutionOpt
                    .map(WorkflowExecution::getExecutionGeneration)
                    .filter(Objects::nonNull)
                    .map(g -> g + 1L)
                    .orElse(1L);

            WorkflowExecution execution = WorkflowExecution.builder()
                    .workflow(updatedWorkflow)
                    .status(WorkflowStatus.RUNNING)
                    .startedAt(startedAt)
                    .lastCompletedExecutionOrder(null)
                    .executionGeneration(nextExecutionGeneration)
                    .versionId(pinnedVersion != null ? pinnedVersion.getId() : null)
                    .versionNumber(pinnedVersion != null ? pinnedVersion.getVersionNumber() : updatedWorkflow.getCurrentVersion())
                    .inputJson(inputJson)
                    .userId(updatedWorkflow.getUserId())
                    .idempotencyKey(normalizedKey)
                    .parentExecutionId(parentExecutionId)
                    .triggerSource(triggerSource)
                    .chainDepth(Math.max(0, chainDepth))
                    .build();

            WorkflowExecution savedExecution = normalizedKey != null
                    ? workflowExecutionRepository.saveAndFlush(execution)
                    : workflowExecutionRepository.save(execution);
            if (savedExecution == null) {
                savedExecution = execution;
            }
            persistExecutionTasks(savedExecution.getId(), updatedWorkflow.getId(), taskRequests);
            String execEventId = UUID.randomUUID().toString();
            String mode = wasCreated ? "INITIAL" : "NEW_EXECUTION";

            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    updatedWorkflow.getId(), savedExecution.getId(), nextExecutionGeneration,
                    previousStatus.name() + "->RUNNING", execEventId)) {
                dispatchExecutionRequest(
                        WorkflowExecutionRequestEvent.builder()
                                .workflowId(updatedWorkflow.getId())
                                .workflowName(pinnedVersion != null ? pinnedVersion.getName() : updatedWorkflow.getName())
                                .userId(updatedWorkflow.getUserId())
                                .tasks(taskRequests)
                                .eventId(execEventId)
                                .executionId(savedExecution.getId())
                                .resume(false)
                                .executionMode(mode)
                                .generation(nextExecutionGeneration)
                                .versionId(savedExecution.getVersionId())
                                .versionNumber(savedExecution.getVersionNumber())
                                .input(request != null ? request.getInput() : null)
                                .build()
                );

                workflowEventPublisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                        .workflowId(updatedWorkflow.getId())
                        .workflowName(updatedWorkflow.getName())
                        .status(updatedWorkflow.getStatus().name())
                        .userId(updatedWorkflow.getUserId())
                        .generation(nextExecutionGeneration)
                        .build());

                recordLifecycleEvent(
                        updatedWorkflow.getId(), savedExecution.getId(), nextExecutionGeneration, execEventId,
                        "WORKFLOW_STARTED", "WORKFLOW", "USER",
                        previousStatus.name(), WorkflowStatus.RUNNING.name(), "INFO",
                        null, null,
                        "Workflow execution #" + savedExecution.getId() + " started (v"
                                + (savedExecution.getVersionNumber() != null ? savedExecution.getVersionNumber() : 1) + ")",
                        Map.of("taskCount", taskRequests.size(), "executionMode", mode,
                                "versionNumber", savedExecution.getVersionNumber() != null ? savedExecution.getVersionNumber() : 1)
                );
            }

            if (workflowMetrics != null) {
                workflowMetrics.recordWorkflowStarted();
            }

            return toExecutionResponse(savedExecution);
        } catch (Exception e) {
            if (workflowAdmissionController != null && admittedByThisCall) {
                try {
                    workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
                } catch (Exception releaseEx) {
                    log.error("Failed to release admission slot after startExecution failure for workflow {}: {}",
                            workflow.getId(), releaseEx.getMessage());
                }
            }
            throw e;
        }
    }

    private <T> T executeInTransaction(java.util.function.Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        org.springframework.transaction.support.TransactionTemplate template =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        return template.execute(status -> action.get());
    }

    private Optional<WorkflowExecution> findExistingExecutionByIdempotencyKeyInNewTx(
            Long workflowId,
            Long userId,
            String idempotencyKey
    ) {
        // The stored execution user_id comes from the workflow, not the caller parameter, so
        // fall back to the workflow-scoped lookup when the parameter is null or finds nothing.
        Optional<WorkflowExecution> found = (userId != null)
                ? queryExistingByIdempotencyKey(workflowId, userId, idempotencyKey)
                : Optional.empty();
        if (found.isPresent()) {
            return found;
        }
        return queryExistingByWorkflowIdempotencyKey(workflowId, idempotencyKey);
    }

    private Optional<WorkflowExecution> queryExistingByIdempotencyKey(
            Long workflowId,
            Long userId,
            String idempotencyKey
    ) {
        if (transactionManager == null) {
            Optional<WorkflowExecution> found = workflowExecutionRepository
                    .findByWorkflowIdAndUserIdAndIdempotencyKey(workflowId, userId, idempotencyKey);
            return found != null ? found : Optional.empty();
        }
        org.springframework.transaction.support.TransactionTemplate readTx =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        readTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        readTx.setReadOnly(true);
        Optional<WorkflowExecution> found = readTx.execute(status ->
                workflowExecutionRepository.findByWorkflowIdAndUserIdAndIdempotencyKey(
                        workflowId, userId, idempotencyKey
                )
        );
        return found != null ? found : Optional.empty();
    }

    private Optional<WorkflowExecution> queryExistingByWorkflowIdempotencyKey(
            Long workflowId,
            String idempotencyKey
    ) {
        if (transactionManager == null) {
            Optional<WorkflowExecution> found = workflowExecutionRepository
                    .findByWorkflowIdAndIdempotencyKey(workflowId, idempotencyKey);
            return found != null ? found : Optional.empty();
        }
        org.springframework.transaction.support.TransactionTemplate readTx =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        readTx.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        readTx.setReadOnly(true);
        Optional<WorkflowExecution> found = readTx.execute(status ->
                workflowExecutionRepository.findByWorkflowIdAndIdempotencyKey(
                        workflowId, idempotencyKey
                )
        );
        return found != null ? found : Optional.empty();
    }

    private com.orynx.orchestrator.workflow.version.WorkflowVersion persistNewVersion(
            Workflow workflow,
            int versionNumber,
            String name,
            String goal,
            java.time.LocalDateTime scheduledAt,
            Long dependsOnWorkflowId,
            Boolean autoTriggerOnDependency,
            List<TaskExecutionRequest> canonicalTasks,
            Long userId
    ) {
        com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition definition =
                com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition.builder()
                        .name(name)
                        .goal(goal)
                        .scheduledAt(scheduledAt != null ? scheduledAt.toString() : null)
                        .dependsOnWorkflowId(dependsOnWorkflowId)
                        .autoTriggerOnDependency(autoTriggerOnDependency)
                        .tasks(canonicalTasks)
                        .build();
        String defJson = toJsonSafe(definition);
        if (defJson == null) {
            throw new IllegalStateException("Failed to serialize canonical workflow version definition");
        }
        com.orynx.orchestrator.workflow.version.WorkflowVersion version =
                com.orynx.orchestrator.workflow.version.WorkflowVersion.builder()
                        .workflow(workflow)
                        .versionNumber(versionNumber)
                        .name(name)
                        .goal(goal)
                        .definitionJson(defJson)
                        .createdAt(System.currentTimeMillis())
                        .createdByUserId(userId)
                        .build();
        return workflowVersionRepository.save(version);
    }

    private com.orynx.orchestrator.workflow.version.WorkflowVersion resolveVersionForStart(
            Workflow workflow,
            Integer requestedVersionNumber
    ) {
        if (workflowVersionRepository == null) {
            return null;
        }
        if (requestedVersionNumber != null) {
            return workflowVersionRepository
                    .findByWorkflowIdAndVersionNumber(workflow.getId(), requestedVersionNumber)
                    .orElseThrow(() -> new WorkflowNotFoundException(
                            "Workflow " + workflow.getId() + " version " + requestedVersionNumber + " not found"
                    ));
        }
        if (workflow.getCurrentVersionId() != null) {
            Optional<com.orynx.orchestrator.workflow.version.WorkflowVersion> byId =
                    workflowVersionRepository.findById(workflow.getCurrentVersionId());
            if (byId.isPresent()) {
                return byId.get();
            }
        }
        return workflowVersionRepository
                .findFirstByWorkflowIdOrderByVersionNumberDesc(workflow.getId())
                .orElse(null);
    }

    private com.orynx.orchestrator.workflow.version.WorkflowVersion resolveVersionByIdOrNumber(
            Long workflowId,
            Long versionId,
            Integer versionNumber
    ) {
        if (workflowVersionRepository == null) {
            return null;
        }
        if (versionId != null) {
            Optional<com.orynx.orchestrator.workflow.version.WorkflowVersion> byId =
                    workflowVersionRepository.findById(versionId);
            if (byId.isPresent()) {
                return byId.get();
            }
        }
        if (versionNumber != null) {
            return workflowVersionRepository
                    .findByWorkflowIdAndVersionNumber(workflowId, versionNumber)
                    .orElse(null);
        }
        return null;
    }

    private List<TaskExecutionRequest> resolveTaskRequestsFromVersionOrDb(
            com.orynx.orchestrator.workflow.version.WorkflowVersion version,
            Long workflowId
    ) {
        if (version != null) {
            com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition def =
                    parseDefinitionJson(version.getDefinitionJson());
            if (def != null && def.getTasks() != null && !def.getTasks().isEmpty()) {
                return def.getTasks();
            }
        }
        return workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(workflowId).stream()
                .map(this::toTaskExecutionRequest)
                .toList();
    }

    private void replaceWorkflowTasksFromValidatedDag(Workflow workflow, DagValidator.ValidatedDag validatedDag) {
        if (workflowTaskDependencyRepository != null && workflow.getId() != null) {
            workflowTaskDependencyRepository.deleteByWorkflowId(workflow.getId());
        }
        workflowTaskRepository.deleteByWorkflowId(workflow.getId());
        workflowTaskRepository.flush();
        persistValidatedDagTasks(workflow, validatedDag);
    }

    private void replaceWorkflowTasksFromDefinition(Workflow workflow, List<TaskExecutionRequest> taskRequests) {
        if (workflowTaskDependencyRepository != null && workflow.getId() != null) {
            workflowTaskDependencyRepository.deleteByWorkflowId(workflow.getId());
        }
        workflowTaskRepository.deleteByWorkflowId(workflow.getId());
        workflowTaskRepository.flush();

        List<WorkflowTask> entities = taskRequests.stream()
                .map(req -> WorkflowTask.builder()
                        .taskKey(req.getTaskKey())
                        .name(req.getName())
                        .taskType(req.getTaskType() != null ? req.getTaskType() : "NOOP")
                        .agentKey(req.getAgentKey())
                        .priority(normalizeTaskPriority(req.getPriority()))
                        .executionOrder(req.getExecutionOrder())
                        .dependsOnJson(req.getDependsOn() != null ? toJsonSafe(req.getDependsOn()) : null)
                        .configJson(req.getConfig() != null && !req.getConfig().isEmpty() ? toJsonSafe(req.getConfig()) : null)
                        .whenJson(req.getWhen() != null && !req.getWhen().isEmpty() ? toJsonSafe(req.getWhen()) : null)
                        .joinPolicy(req.getJoinPolicy() != null ? req.getJoinPolicy() : "ALL_SUCCESS")
                        .retryPolicyJson(req.getRetryPolicy() != null && !req.getRetryPolicy().isEmpty() ? toJsonSafe(req.getRetryPolicy()) : null)
                        .timeoutMs(req.getTimeoutMs() != null ? req.getTimeoutMs() : DagValidator.DEFAULT_TIMEOUT_MS)
                        .maxRetries(req.getMaxRetries() != null ? req.getMaxRetries() : DagValidator.DEFAULT_MAX_RETRIES)
                        .status(TaskStatus.PENDING)
                        .workflow(workflow)
                        .build())
                .toList();
        workflowTaskRepository.saveAll(entities);

        if (workflowTaskDependencyRepository != null && workflow.getId() != null) {
            List<WorkflowTaskDependency> edges = taskRequests.stream()
                    .filter(req -> req.getDependsOn() != null && !req.getDependsOn().isEmpty())
                    .flatMap(req -> req.getDependsOn().stream()
                            .map(dep -> WorkflowTaskDependency.builder()
                                    .workflowId(workflow.getId())
                                    .taskKey(req.getTaskKey())
                                    .dependsOnTaskKey(dep)
                                    .build()))
                    .toList();
            if (!edges.isEmpty()) {
                workflowTaskDependencyRepository.saveAll(edges);
            }
        }
    }

    private com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition parseDefinitionJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition def =
                    dagObjectMapper.readValue(json, com.orynx.orchestrator.workflow.version.WorkflowVersionDefinition.class);
            if (def != null && def.getTasks() != null) {
                for (TaskExecutionRequest task : def.getTasks()) {
                    if (task != null) {
                        task.setPriority(normalizeTaskPriority(task.getPriority()));
                    }
                }
            }
            return def;
        } catch (Exception e) {
            log.warn("Failed to parse workflow version definitionJson: {}", e.getMessage());
            return null;
        }
    }

    private com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse toVersionDetailResponse(
            com.orynx.orchestrator.workflow.version.WorkflowVersion v,
            Integer currentVersion
    ) {
        return com.orynx.orchestrator.workflow.dto.WorkflowVersionDetailResponse.builder()
                .id(v.getId())
                .workflowId(v.getWorkflow().getId())
                .versionNumber(v.getVersionNumber())
                .name(v.getName())
                .goal(v.getGoal())
                .createdAt(v.getCreatedAt())
                .createdByUserId(v.getCreatedByUserId())
                .current(Objects.equals(v.getVersionNumber(), currentVersion))
                .definition(parseDefinitionJson(v.getDefinitionJson()))
                .build();
    }

    private void recordLifecycleEvent(
            Long workflowId,
            Long executionId,
            Long generation,
            String eventId,
            String eventType,
            String eventCategory,
            String actorType,
            String previousState,
            String newState,
            String outcome,
            Integer attemptNumber,
            String causationId,
            String message,
            java.util.Map<String, Object> metadata
    ) {
        if (workflowEventRecorder == null || workflowId == null) {
            return;
        }
        workflowEventRecorder.record(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                .workflowId(workflowId)
                .executionId(executionId)
                .generation(generation)
                .eventId(eventId)
                .eventType(eventType)
                .eventCategory(eventCategory)
                .sourceService("orchestrator-service")
                .actorType(actorType)
                .previousState(previousState)
                .newState(newState)
                .outcome(outcome)
                .attemptNumber(attemptNumber)
                .causationId(causationId)
                .message(message)
                .metadata(metadata)
                .build());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.memory.MemoryServiceClient memoryServiceClient;

    private void dispatchExecutionRequest(WorkflowExecutionRequestEvent event) {
        if (event.getGeneration() == null || event.getGeneration() <= 0L) {
            throw new IllegalStateException("WorkflowExecutionRequestEvent must carry positive generation");
        }
        java.util.List<String> assignedAgentKeys = (event.getTasks() != null && !event.getTasks().isEmpty())
                ? event.getTasks().stream()
                        .map(TaskExecutionRequest::getAgentKey)
                        .filter(k -> k != null && !k.isBlank())
                        .distinct()
                        .toList()
                : java.util.List.of();
        if (agentService != null
                && event.getUserId() != null
                && !assignedAgentKeys.isEmpty()
                && event.getAgents() == null) {
            event.setAgents(agentService.buildSafeAgentProfiles(event.getUserId(), assignedAgentKeys));
        }
        boolean useRemoteMemoryService = memoryServiceClient != null && memoryServiceClient.isEnabled();
        if ((useRemoteMemoryService || organizationalMemoryService != null)
                && event.getUserId() != null
                && event.getWorkflowId() != null
                && (event.getMemory() == null || event.getAgentMemories() == null)) {
            com.orynx.orchestrator.memory.OrganizationalMemoryService.ExecutionMemoryBundle bundle =
                    useRemoteMemoryService
                            ? memoryServiceClient.fetchExecutionMemoryBundle(
                                    event.getUserId(), event.getWorkflowId(), event.getExecutionId(), assignedAgentKeys
                            )
                            : organizationalMemoryService.buildExecutionMemoryBundle(
                                    event.getUserId(), event.getWorkflowId(), event.getExecutionId(), assignedAgentKeys
                            );
            if (event.getMemory() == null) {
                event.setMemory(bundle.memory());
            }
            if (event.getAgentMemories() == null) {
                event.setAgentMemories(bundle.agentMemories());
            }
        }
        if (outboxWriter != null && outboxWriter.isWriteEnabled()) {
            outboxWriter.enqueue(
                    event.getEventId(),
                    event.getWorkflowId(),
                    "WorkflowExecutionRequestEvent",
                    ExecutionRequestProducer.TOPIC,
                    event
            );
        } else {
            executionRequestProducer.publishExecutionRequest(event);
        }
    }

    private void dispatchWorkflowCancelled(WorkflowCancelledEvent event) {
        if (event.getGeneration() == null || event.getGeneration() <= 0L) {
            throw new IllegalStateException("WorkflowCancelledEvent must carry positive generation");
        }
        if (outboxWriter != null && outboxWriter.isWriteEnabled()) {
            outboxWriter.enqueue(
                    event.getEventId(),
                    event.getWorkflowId(),
                    "WorkflowCancelledEvent",
                    WorkflowCancellationProducer.TOPIC,
                    event
            );
        } else {
            workflowCancellationProducer.publishWorkflowCancelled(event);
        }
    }

    private void dispatchWorkflowPaused(WorkflowPausedEvent event) {
        if (event.getGeneration() == null || event.getGeneration() <= 0L) {
            throw new IllegalStateException("WorkflowPausedEvent must carry positive generation");
        }
        if (outboxWriter != null && outboxWriter.isWriteEnabled()) {
            outboxWriter.enqueue(
                    event.getEventId(),
                    event.getWorkflowId(),
                    "WorkflowPausedEvent",
                    WorkflowPauseProducer.TOPIC,
                    event
            );
        } else {
            workflowPauseProducer.publishWorkflowPaused(event);
        }
    }

    private void dispatchWorkflowResumed(WorkflowResumedEvent event) {
        if (event.getGeneration() == null || event.getGeneration() <= 0L) {
            throw new IllegalStateException("WorkflowResumedEvent must carry positive generation");
        }
        if (outboxWriter != null && outboxWriter.isWriteEnabled()) {
            outboxWriter.enqueue(
                    event.getEventId(),
                    event.getWorkflowId(),
                    "WorkflowResumedEvent",
                    WorkflowResumeProducer.TOPIC,
                    event
            );
        } else {
            workflowResumeProducer.publishWorkflowResumed(event);
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    @Transactional(readOnly = true)
    public WorkflowExecutionResponse getExecutionById(Long workflowId, Long executionId) {
        getWorkflow(workflowId, UserContext.getUserId());
        WorkflowExecution execution = workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));
        java.util.Map<Long, Long> parentMap = buildParentWorkflowIdMap(java.util.List.of(execution));
        return toExecutionResponse(execution, parentMap);
    }

    @Transactional(readOnly = true)
    public List<WorkflowTask> getExecutionTasks(Long workflowId, Long executionId) {
        Workflow workflow = getWorkflow(workflowId, UserContext.getUserId());
        workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));
        return loadTasksForExecution(workflow, executionId);
    }

    @Transactional(readOnly = true)
    public List<WorkflowExecutionResponse> getChildExecutions(Long workflowId, Long executionId) {
        Long userId = UserContext.getUserId();
        Workflow workflow = getWorkflow(workflowId, userId);
        workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));
        List<WorkflowExecution> children = workflowExecutionRepository
                .findByParentExecutionIdAndWorkflow_UserIdOrderByStartedAtDescIdDesc(executionId, userId);
        // parent is the current execution in current workflow
        java.util.Map<Long, Long> parentMap = new java.util.HashMap<>();
        parentMap.put(executionId, workflowId);
        return children.stream()
                .map(ch -> toExecutionResponse(ch, parentMap))
                .toList();
    }

    private List<WorkflowTask> loadTasksForExecution(Workflow workflow, Long executionId) {
        if (workflowExecutionTaskRepository != null && executionId != null) {
            List<com.orynx.orchestrator.execution.WorkflowExecutionTask> execTasks =
                    workflowExecutionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(executionId);
            if (!execTasks.isEmpty()) {
                return execTasks.stream().map(et -> WorkflowTask.builder()
                        .id(et.getId())
                        .taskKey(et.getTaskKey())
                        .name(et.getName())
                        .taskType(et.getTaskType())
                        .agentKey(et.getAgentKey())
                        .priority(normalizeTaskPriority(et.getPriority()))
                        .status(et.getStatus())
                        .executionOrder(et.getExecutionOrder())
                        .dependsOnJson(et.getDependsOnJson())
                        .configJson(et.getConfigJson())
                        .whenJson(et.getWhenJson())
                        .joinPolicy(et.getJoinPolicy())
                        .retryPolicyJson(et.getRetryPolicyJson())
                        .timeoutMs(et.getTimeoutMs())
                        .outputJson(et.getOutputJson())
                        .errorMessage(et.getErrorMessage())
                        .startedAt(et.getStartedAt())
                        .completedAt(et.getCompletedAt())
                        .retryCount(et.getRetryCount())
                        .maxRetries(et.getMaxRetries())
                        .workflow(workflow)
                        .build()).toList();
            }
        }
        return workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(workflow.getId());
    }

    @Transactional
    public WorkflowExecutionResponse cancelExecution(Long workflowId, Long executionId) {
        return cancelExecution(workflowId, executionId, UserContext.getUserId());
    }

    @Transactional
    public WorkflowExecutionResponse cancelExecution(Long workflowId, Long executionId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);
        WorkflowExecution execution = workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));

        if (humanWaitRepository != null) {
            long cancelTs = System.currentTimeMillis();
            for (com.orynx.orchestrator.hitl.HumanWait pendingWait : humanWaitRepository.findByExecutionIdAndStatus(
                    executionId, com.orynx.orchestrator.hitl.HumanWaitStatus.PENDING)) {
                pendingWait.setStatus(com.orynx.orchestrator.hitl.HumanWaitStatus.CANCELLED);
                pendingWait.setResumeDispatchStatus(com.orynx.orchestrator.hitl.ResumeDispatchStatus.NOT_REQUIRED);
                pendingWait.setUpdatedAt(cancelTs);
                humanWaitRepository.save(pendingWait);
            }
        }

        if (execution.getStatus() == WorkflowStatus.CANCELLED) {
            return toExecutionResponse(execution);
        }
        if (execution.getStatus() == WorkflowStatus.COMPLETED || execution.getStatus() == WorkflowStatus.FAILED) {
            throw new IllegalStateException("Cannot cancel execution " + executionId + ": terminal state " + execution.getStatus());
        }

        long effectiveGeneration = execution.getExecutionGeneration() != null && execution.getExecutionGeneration() > 0L
                ? execution.getExecutionGeneration()
                : 1L;
        String cancelEventId = UUID.randomUUID().toString();
        execution.setStatus(WorkflowStatus.CANCELLED);
        long completedTime = System.currentTimeMillis();
        execution.setCompletedAt(completedTime);
        if (execution.getStartedAt() != null) {
            execution.setDurationMs(completedTime - execution.getStartedAt());
        }
        WorkflowExecution saved = workflowExecutionRepository.save(execution);

        long remainingRunning = workflowExecutionRepository.countByWorkflowIdAndStatusIn(workflowId, List.of(WorkflowStatus.RUNNING));
        long remainingPaused = workflowExecutionRepository.countByWorkflowIdAndStatusIn(workflowId, List.of(WorkflowStatus.PAUSED));
        WorkflowStatus summary = remainingRunning > 0 ? WorkflowStatus.RUNNING
                : (remainingPaused > 0 ? WorkflowStatus.PAUSED : WorkflowStatus.CANCELLED);
        workflow.setStatus(summary);
        if (remainingRunning == 0 && remainingPaused == 0) {
            workflow.setCompletedAt(completedTime);
        }
        workflowRepository.save(workflow);

        if (workflowAdmissionController != null && remainingRunning == 0) {
            workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
        }
        if (summary == WorkflowStatus.CANCELLED) {
            syncMissionLifecycle(workflowId, WorkflowStatus.CANCELLED, effectiveGeneration,
                    "Workflow execution cancelled", cancelEventId);
        }

        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                workflowId, executionId, effectiveGeneration, "CANCELLED", cancelEventId)) {
            dispatchWorkflowCancelled(
                    WorkflowCancelledEvent.builder()
                            .workflowId(workflowId)
                            .executionId(executionId)
                            .workflowName(workflow.getName())
                            .eventId(cancelEventId)
                            .generation(effectiveGeneration)
                            .build()
            );
            workflowEventPublisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(workflowId)
                    .executionId(executionId)
                    .workflowName(workflow.getName())
                    .status(summary.name())
                    .userId(workflow.getUserId())
                    .generation(effectiveGeneration)
                    .build());
            recordLifecycleEvent(
                    workflowId, executionId, effectiveGeneration, cancelEventId,
                    "WORKFLOW_CANCELLED", "CONTROL", "USER",
                    null, WorkflowStatus.CANCELLED.name(), "CANCELLED",
                    null, null,
                    "Execution cancellation requested and applied",
                    null
            );
            if (workflowMetrics != null) {
                workflowMetrics.recordWorkflowCancelled();
            }
        }
        return toExecutionResponse(saved);
    }

    @Transactional
    public WorkflowExecutionResponse pauseExecution(Long workflowId, Long executionId) {
        return pauseExecution(workflowId, executionId, UserContext.getUserId());
    }

    @Transactional
    public WorkflowExecutionResponse pauseExecution(Long workflowId, Long executionId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);
        WorkflowExecution execution = workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));

        if (execution.getStatus() != WorkflowStatus.RUNNING) {
            throw new IllegalStateException("Cannot pause execution " + executionId + ": current state is " + execution.getStatus());
        }

        long effectiveGeneration = execution.getExecutionGeneration() != null && execution.getExecutionGeneration() > 0L
                ? execution.getExecutionGeneration()
                : 1L;
        String pauseEventId = UUID.randomUUID().toString();
        execution.setStatus(WorkflowStatus.PAUSED);
        WorkflowExecution saved = workflowExecutionRepository.save(execution);

        long remainingRunning = workflowExecutionRepository.countByWorkflowIdAndStatusIn(workflowId, List.of(WorkflowStatus.RUNNING));
        WorkflowStatus summary = remainingRunning > 0 ? WorkflowStatus.RUNNING : WorkflowStatus.PAUSED;
        workflow.setStatus(summary);
        workflowRepository.save(workflow);

        if (workflowAdmissionController != null && remainingRunning == 0) {
            workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
        }
        if (summary == WorkflowStatus.PAUSED) {
            syncMissionLifecycle(workflowId, WorkflowStatus.PAUSED, effectiveGeneration,
                    "Workflow execution paused", pauseEventId);
        }

        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                workflowId, executionId, effectiveGeneration, "RUNNING->PAUSED", pauseEventId)) {
            dispatchWorkflowPaused(
                    WorkflowPausedEvent.builder()
                            .workflowId(workflowId)
                            .executionId(executionId)
                            .workflowName(workflow.getName())
                            .eventId(pauseEventId)
                            .generation(effectiveGeneration)
                            .build()
            );
            workflowEventPublisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(workflowId)
                    .executionId(executionId)
                    .workflowName(workflow.getName())
                    .status(summary.name())
                    .userId(workflow.getUserId())
                    .generation(effectiveGeneration)
                    .build());
            recordLifecycleEvent(
                    workflowId, executionId, effectiveGeneration, pauseEventId,
                    "WORKFLOW_PAUSE_REQUESTED", "CONTROL", "USER",
                    WorkflowStatus.RUNNING.name(), WorkflowStatus.PAUSED.name(), "WARNING",
                    null, null,
                    "Execution pause requested",
                    null
            );
        }
        return toExecutionResponse(saved);
    }

    @Transactional
    public WorkflowExecutionResponse resumeExecution(Long workflowId, Long executionId) {
        return resumeExecution(workflowId, executionId, UserContext.getUserId());
    }

    @Transactional
    public WorkflowExecutionResponse resumeExecution(Long workflowId, Long executionId, Long userId) {
        Workflow workflow = getWorkflowForUpdate(workflowId, userId);
        WorkflowExecution execution = workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId)
                .orElseThrow(() -> new WorkflowNotFoundException("Execution " + executionId + " not found for workflow " + workflowId));

        if (humanWaitRepository != null && humanWaitRepository.existsByExecutionIdAndStatus(
                executionId, com.orynx.orchestrator.hitl.HumanWaitStatus.PENDING)) {
            throw new IllegalStateException(
                    "Cannot resume execution " + executionId + ": pending human wait requires response first");
        }

        if (execution.getStatus() != WorkflowStatus.PAUSED) {
            throw new IllegalStateException("Cannot resume execution " + executionId + ": current state is " + execution.getStatus());
        }

        List<WorkflowTask> execTasks = loadTasksForExecution(workflow, executionId);
        boolean isDagWorkflow = execTasks.stream().anyMatch(t -> t.getDependsOnJson() != null);
        List<TaskExecutionRequest> tasksToDispatch;
        List<String> completedTaskKeys = null;
        Map<String, Map<String, Object>> completedTaskOutputs = new java.util.LinkedHashMap<>();
        if (isDagWorkflow) {
            List<WorkflowTask> incompleteTasks = execTasks.stream()
                    .filter(task -> task.getStatus() != TaskStatus.COMPLETED && task.getStatus() != TaskStatus.SKIPPED)
                    .toList();
            completedTaskKeys = execTasks.stream()
                    .filter(task -> task.getStatus() == TaskStatus.COMPLETED)
                    .map(task -> (task.getTaskKey() != null && !task.getTaskKey().isBlank())
                            ? task.getTaskKey()
                            : (task.getExecutionOrder() != null ? "task-" + task.getExecutionOrder() : null))
                    .filter(Objects::nonNull)
                    .toList();
            for (WorkflowTask task : execTasks) {
                if (task.getStatus() == TaskStatus.COMPLETED && task.getOutputJson() != null && !task.getOutputJson().isBlank()) {
                    String key = (task.getTaskKey() != null && !task.getTaskKey().isBlank())
                            ? task.getTaskKey()
                            : (task.getExecutionOrder() != null ? "task-" + task.getExecutionOrder() : null);
                    if (key != null) {
                        Map<String, Object> parsedOut = parseInputMap(task.getOutputJson());
                        if (parsedOut != null) {
                            completedTaskOutputs.put(key, parsedOut);
                        }
                    }
                }
            }
            if (incompleteTasks.isEmpty() && completedTaskKeys.isEmpty()) {
                throw new IllegalStateException("No remaining tasks to resume for execution " + executionId);
            }
            tasksToDispatch = execTasks.stream().map(this::toTaskExecutionRequest).toList();
        } else {
            int resumeFromOrder = execution.getLastCompletedExecutionOrder() == null ? 0 : execution.getLastCompletedExecutionOrder();
            tasksToDispatch = execTasks.stream()
                    .filter(task -> task.getStatus() != TaskStatus.COMPLETED
                            && (task.getExecutionOrder() == null || task.getExecutionOrder() > resumeFromOrder))
                    .map(this::toTaskExecutionRequest)
                    .toList();
            if (tasksToDispatch.isEmpty()) {
                throw new IllegalStateException("No remaining tasks to resume for execution " + executionId);
            }
        }

        long nextGen = (execution.getExecutionGeneration() != null ? execution.getExecutionGeneration() : 1L) + 1L;
        long runningBefore = workflowExecutionRepository.countByWorkflowIdAndStatusIn(workflowId, List.of(WorkflowStatus.RUNNING));
        boolean admitted = false;
        if (workflowAdmissionController != null && runningBefore == 0) {
            workflowAdmissionController.tryAdmit(workflow.getId(), workflow.getUserId());
            admitted = true;
        }
        try {
            workflow.setStatus(WorkflowStatus.RUNNING);
            workflowRepository.save(workflow);
            execution.setStatus(WorkflowStatus.RUNNING);
            execution.setExecutionGeneration(nextGen);
            WorkflowExecution saved = workflowExecutionRepository.save(execution);

            String resumeEventId = UUID.randomUUID().toString();
            String execReqEventId = UUID.randomUUID().toString();
            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    workflowId, executionId, nextGen, "PAUSED->RUNNING", resumeEventId)) {
                dispatchWorkflowResumed(
                        WorkflowResumedEvent.builder()
                                .workflowId(workflowId)
                                .executionId(executionId)
                                .workflowName(workflow.getName())
                                .eventId(resumeEventId)
                                .generation(nextGen)
                                .build()
                );
            }
            try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                    workflowId, executionId, nextGen, "PAUSED->RUNNING", execReqEventId)) {
                com.orynx.orchestrator.workflow.version.WorkflowVersion pinnedVersion =
                        resolveVersionByIdOrNumber(workflowId, execution.getVersionId(), execution.getVersionNumber());
                List<TaskExecutionRequest> pinnedTasks = isDagWorkflow && pinnedVersion != null
                        ? resolveTaskRequestsFromVersionOrDb(pinnedVersion, workflowId)
                        : tasksToDispatch;
                dispatchExecutionRequest(
                        WorkflowExecutionRequestEvent.builder()
                                .workflowId(workflowId)
                                .workflowName(pinnedVersion != null ? pinnedVersion.getName() : workflow.getName())
                                .userId(workflow.getUserId())
                                .tasks(pinnedTasks)
                                .eventId(execReqEventId)
                                .executionId(executionId)
                                .resume(true)
                                .executionMode("RESUME")
                                .completedTaskKeys(completedTaskKeys)
                                .completedTaskOutputs(completedTaskOutputs.isEmpty() ? null : completedTaskOutputs)
                                .generation(nextGen)
                                .versionId(execution.getVersionId())
                                .versionNumber(execution.getVersionNumber())
                                .input(parseInputMap(execution.getInputJson()))
                                .build()
                );
                workflowEventPublisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                        .workflowId(workflowId)
                        .executionId(executionId)
                        .workflowName(workflow.getName())
                        .status(WorkflowStatus.RUNNING.name())
                        .userId(workflow.getUserId())
                        .generation(nextGen)
                        .build());
            }
            return toExecutionResponse(saved);
        } catch (Exception e) {
            if (workflowAdmissionController != null && admitted) {
                try {
                    workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
                } catch (Exception ignored) {}
            }
            throw e;
        }
    }

    private void validateNoDependencyCycle(Long workflowId, Workflow candidateParent) {
        java.util.Set<Long> visited = new java.util.HashSet<>();
        visited.add(workflowId);
        Workflow cursor = candidateParent;
        int hops = 0;
        while (cursor != null && hops < 32) {
            Long cursorId = cursor.getId();
            if (cursorId != null && !visited.add(cursorId)) {
                throw new IllegalArgumentException(
                        "Dependency cycle detected involving workflow " + workflowId
                );
            }
            cursor = cursor.getDependsOnWorkflow();
            hops++;
        }
        if (cursor != null) {
            throw new IllegalArgumentException(
                    "Workflow dependency chain exceeds maximum allowed depth of 32"
            );
        }
    }

    private WorkflowExecutionResponse toExecutionResponse(WorkflowExecution execution) {
        java.util.Map<Long, Long> parentMap = java.util.Collections.emptyMap();
        if (execution.getParentExecutionId() != null) {
            parentMap = buildParentWorkflowIdMap(java.util.List.of(execution));
        }
        return toExecutionResponse(execution, parentMap);
    }

    private WorkflowExecutionResponse toExecutionResponse(WorkflowExecution execution, java.util.Map<Long, Long> parentWorkflowIdByExecId) {
        Long wfId = execution.getWorkflow() != null ? execution.getWorkflow().getId() : null;
        Long parentWfId = null;
        if (execution.getParentExecutionId() != null && parentWorkflowIdByExecId != null) {
            parentWfId = parentWorkflowIdByExecId.get(execution.getParentExecutionId());
        }
        return WorkflowExecutionResponse.builder()
                .id(execution.getId())
                .workflowId(wfId)
                .status(execution.getStatus())
                .startedAt(execution.getStartedAt())
                .completedAt(execution.getCompletedAt())
                .durationMs(execution.getDurationMs())
                .executionGeneration(execution.getExecutionGeneration())
                .versionId(execution.getVersionId())
                .versionNumber(execution.getVersionNumber())
                .inputJson(execution.getInputJson())
                .outputJson(execution.getOutputJson())
                .parentExecutionId(execution.getParentExecutionId())
                .parentWorkflowId(parentWfId)
                .triggerSource(execution.getTriggerSource())
                .chainDepth(execution.getChainDepth())
                .idempotencyKey(execution.getIdempotencyKey())
                .build();
    }

    private java.util.Map<Long, Long> buildParentWorkflowIdMap(java.util.Collection<WorkflowExecution> executions) {
        java.util.Set<Long> parentIds = executions.stream()
                .map(WorkflowExecution::getParentExecutionId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        if (parentIds.isEmpty()) return java.util.Collections.emptyMap();
        java.util.Map<Long, Long> map = new java.util.HashMap<>();
        for (WorkflowExecution pe : workflowExecutionRepository.findAllByIdWithWorkflow(parentIds)) {
            if (pe.getWorkflow() != null) {
                map.put(pe.getId(), pe.getWorkflow().getId());
            }
        }
        return map;
    }

    private Map<String, Object> parseInputMap(String inputJson) {
        if (inputJson == null || inputJson.isBlank()) {
            return null;
        }
        try {
            return dagObjectMapper.readValue(inputJson, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private void persistExecutionTasks(Long executionId, Long workflowId, List<TaskExecutionRequest> taskRequests) {
        if (workflowExecutionTaskRepository == null || executionId == null || taskRequests == null || taskRequests.isEmpty()) {
            return;
        }
        List<com.orynx.orchestrator.execution.WorkflowExecutionTask> rows = new java.util.ArrayList<>(taskRequests.size());
        for (int i = 0; i < taskRequests.size(); i++) {
            TaskExecutionRequest req = taskRequests.get(i);
            String key = (req.getTaskKey() != null && !req.getTaskKey().isBlank())
                    ? req.getTaskKey()
                    : "task-" + (i + 1);
            rows.add(com.orynx.orchestrator.execution.WorkflowExecutionTask.builder()
                    .executionId(executionId)
                    .workflowId(workflowId)
                    .taskKey(key)
                    .name(req.getName())
                    .taskType(req.getTaskType() != null ? req.getTaskType() : "NOOP")
                    .agentKey(req.getAgentKey())
                    .priority(normalizeTaskPriority(req.getPriority()))
                    .status(TaskStatus.PENDING)
                    .executionOrder(req.getExecutionOrder() != null ? req.getExecutionOrder() : i + 1)
                    .dependsOnJson(toExecutionTaskJson(req.getDependsOn()))
                    .configJson(toExecutionTaskJson(req.getConfig()))
                    .whenJson(toExecutionTaskJson(req.getWhen()))
                    .joinPolicy(req.getJoinPolicy())
                    .retryPolicyJson(toExecutionTaskJson(req.getRetryPolicy()))
                    .timeoutMs(req.getTimeoutMs() != null ? req.getTimeoutMs() : 30_000L)
                    .retryCount(0)
                    .maxRetries(req.getMaxRetries() != null ? req.getMaxRetries() : 3)
                    .build());
        }
        workflowExecutionTaskRepository.saveAll(rows);
    }

    private String toExecutionTaskJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return dagObjectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return null;
        }
    }
}
