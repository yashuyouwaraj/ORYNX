package com.orynx.orchestrator.execution;

import com.orynx.orchestrator.common.metrics.WorkflowMetrics;
import com.orynx.orchestrator.common.observability.WorkflowTracingHelper;
import com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.execution.event.TaskStartedEvent;
import com.orynx.orchestrator.execution.event.WorkflowCompletedEvent;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowEventPublisher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStateValidator;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionEvent;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Slf4j
public class ExecutionEventConsumer {
    private final WorkflowRepository workflowRepository;
    private final WorkflowTaskRepository workflowTaskRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final WorkflowEventPublisher workflowEventPublisher;

    @Autowired(required = false)
    private WorkflowMetrics workflowMetrics;

    @Autowired(required = false)
    private com.orynx.orchestrator.coordination.admission.WorkflowAdmissionController workflowAdmissionController;

    @Autowired(required = false)
    private com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder;

    @Autowired(required = false)
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired(required = false)
    private com.orynx.orchestrator.hitl.HumanWaitService humanWaitService;

    @Autowired(required = false)
    private com.orynx.orchestrator.agent.AgentMessageRepository agentMessageRepository;

    @Autowired(required = false)
    private com.orynx.orchestrator.agent.AgentRepository agentRepository;

    @Autowired(required = false)
    private com.orynx.orchestrator.outbox.OutboxWriter outboxWriter;

    @Autowired(required = false)
    private com.orynx.orchestrator.agent.org.MissionLifecycleService missionLifecycleService;

    private static final int MAX_HANDOFF_PAYLOAD_BYTES = 16_384;

    public void setAgentRepository(com.orynx.orchestrator.agent.AgentRepository agentRepository) {
        this.agentRepository = agentRepository;
    }

    private final com.fasterxml.jackson.databind.ObjectMapper handoffDepsMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @PersistenceContext
    private EntityManager entityManager;

    public void setHumanWaitService(com.orynx.orchestrator.hitl.HumanWaitService humanWaitService) {
        this.humanWaitService = humanWaitService;
    }

    public void setWorkflowEventRecorder(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder workflowEventRecorder) {
        this.workflowEventRecorder = workflowEventRecorder;
    }

    public void setWorkflowAdmissionController(com.orynx.orchestrator.coordination.admission.WorkflowAdmissionController workflowAdmissionController) {
        this.workflowAdmissionController = workflowAdmissionController;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.memory.TaskMemoryWriteBackService taskMemoryWriteBackService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.chain.WorkflowChainDispatcher workflowChainDispatcher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.orynx.orchestrator.httptrigger.HttpTriggerExecutionWaiter httpTriggerExecutionWaiter;

    @org.springframework.beans.factory.annotation.Value("${orynx.chain.after-commit-wakeup:true}")
    private boolean chainAfterCommitWakeup = true;

    public void setTaskMemoryWriteBackService(com.orynx.orchestrator.memory.TaskMemoryWriteBackService taskMemoryWriteBackService) {
        this.taskMemoryWriteBackService = taskMemoryWriteBackService;
    }

    public ExecutionEventConsumer(
            WorkflowRepository workflowRepository,
            WorkflowTaskRepository workflowTaskRepository,
            WorkflowExecutionRepository workflowExecutionRepository
    ) {
        this(workflowRepository, workflowTaskRepository, workflowExecutionRepository, null);
    }

    @Autowired
    public ExecutionEventConsumer(
            WorkflowRepository workflowRepository,
            WorkflowTaskRepository workflowTaskRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            WorkflowEventPublisher workflowEventPublisher
    ) {
        this.workflowRepository = workflowRepository;
        this.workflowTaskRepository = workflowTaskRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.workflowEventPublisher = workflowEventPublisher;
    }

    @KafkaListener(
            topics = "task-started",
            groupId = "orchestrator-service",
            properties = {
                    "spring.json.value.default.type=com.orynx.orchestrator.execution.event.TaskStartedEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    @Transactional
    public void consumeTaskStarted(TaskStartedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Received null or malformed TaskStartedEvent. Ignoring.");
            return;
        }
        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                event.getWorkflowId(), null, event.getGeneration(), "TASK_STARTED", event.getEventId())) {
            log.info("Task Started -> Workflow: {}, Task: {}, gen={}",
                    event.getWorkflowName(), event.getTaskName(), event.getGeneration());

        Optional<WorkflowTask> taskOptional = findTask(event.getWorkflowId(), event.getTaskKey(), event.getExecutionOrder());

        if (taskOptional.isEmpty()) {
            log.warn(
                    "Task not found for workflow {} order {}",
                    event.getWorkflowId(),
                    event.getExecutionOrder()
            );
            return;
        }

        WorkflowTask task = taskOptional.get();

        Optional<WorkflowExecution> executionOptional = resolveExecution(event.getWorkflowId(), event.getExecutionId());
        if (executionOptional.isPresent()) {
            WorkflowExecution execution = executionOptional.get();
            if (entityManager != null) {
                entityManager.detach(execution);
            }
            if (execution.getStatus() == WorkflowStatus.CANCELLED
                    || execution.getStatus() == WorkflowStatus.PAUSED
                    || execution.getStatus() == WorkflowStatus.COMPLETED
                    || execution.getStatus() == WorkflowStatus.FAILED) {
                log.info("Execution {} for workflow {} is in state {}. Suppressing task-started event for task {}.",
                        execution.getId(), event.getWorkflowId(), execution.getStatus(), task.getName());
                return;
            }
            Long beforeGen = execution.getExecutionGeneration();
            if (isStaleGeneration(execution, event.getGeneration(), event.getWorkflowId(), "task-started")) {
                return;
            }
            if (!Objects.equals(beforeGen, execution.getExecutionGeneration()) && execution.getId() != null) {
                workflowExecutionRepository.advanceExecutionGenerationIfHigher(
                        execution.getId(), execution.getExecutionGeneration());
            }
            int execTaskResult = updateExecutionTaskStarted(execution.getId(), event.getTaskKey(), event.getExecutionOrder());
            if (execTaskResult == 0) {
                log.info("Execution task {} for execution {} already RUNNING/terminal. Suppressing duplicate task-started event.",
                        task.getName(), execution.getId());
                return;
            }
            if (execTaskResult == 1) {
                task.setStatus(TaskStatus.RUNNING);
                task.setStartedAt(System.currentTimeMillis());
                workflowTaskRepository.save(task);
                String taskAgentKey = resolveAgentKey(event.getAgentKey(), task.getAgentKey());
                recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                        .workflowId(event.getWorkflowId())
                        .taskId(task.getId())
                        .executionId(execution.getId())
                        .taskName(task.getName())
                        .generation(event.getGeneration())
                        .eventId(event.getEventId())
                        .eventType("TASK_STARTED")
                        .eventCategory("TASK")
                        .sourceService("execution-service")
                        .actorType(taskAgentKey != null ? "AGENT" : "WORKER")
                        .previousState(TaskStatus.PENDING.name())
                        .newState(TaskStatus.RUNNING.name())
                        .outcome("INFO")
                        .message("Task " + task.getName() + " started")
                        .metadata(taskAgentKey != null ? java.util.Map.of("agentKey", taskAgentKey) : null)
                        .build());
                if (workflowEventPublisher != null) {
                    workflowEventPublisher.publishTaskUpdate(
                            com.orynx.orchestrator.workflow.task.dto.TaskExecutionEvent.builder()
                                    .workflowId(event.getWorkflowId())
                                    .executionId(execution.getId())
                                    .taskId(task.getId())
                                    .taskName(task.getName())
                                    .status(TaskStatus.RUNNING.name())
                                    .generation(event.getGeneration())
                                    .eventId(event.getEventId())
                                    .timestamp(task.getStartedAt())
                                    .build(),
                            null
                    );
                }
                return;
            }
        } else {
            Optional<Workflow> workflowOptional = workflowRepository.findById(event.getWorkflowId());
            if (workflowOptional.isPresent()) {
                WorkflowStatus wfStatus = workflowOptional.get().getStatus();
                if (wfStatus == WorkflowStatus.CANCELLED
                        || wfStatus == WorkflowStatus.PAUSED
                        || wfStatus == WorkflowStatus.COMPLETED
                        || wfStatus == WorkflowStatus.FAILED) {
                    log.info("Workflow {} is in state {}. Suppressing task-started event for task {}.",
                            event.getWorkflowId(), wfStatus, task.getName());
                    return;
                }
            }
        }

        if (task.getStatus() == TaskStatus.COMPLETED
                || task.getStatus() == TaskStatus.FAILED
                || task.getStatus() == TaskStatus.SKIPPED
                || task.getStatus() == TaskStatus.CANCELLED) {
            log.info("Task {} for workflow {} is already in terminal state {}. Suppressing out-of-order task-started event.",
                    task.getName(), event.getWorkflowId(), task.getStatus());
            return;
        }

        if (task.getStatus() == TaskStatus.RUNNING && task.getStartedAt() != null) {
            log.info("Task {} for workflow {} is already RUNNING. Suppressing duplicate task-started event.",
                    task.getName(), event.getWorkflowId());
            return;
        }

        task.setStatus(TaskStatus.RUNNING);
        task.setStartedAt(System.currentTimeMillis());

        workflowTaskRepository.save(task);
        if (workflowEventPublisher != null) {
            workflowEventPublisher.publishTaskUpdate(
                    com.orynx.orchestrator.workflow.task.dto.TaskExecutionEvent.builder()
                            .workflowId(event.getWorkflowId())
                            .executionId(executionOptional.map(WorkflowExecution::getId).orElse(null))
                            .taskId(task.getId())
                            .taskName(task.getName())
                            .status(TaskStatus.RUNNING.name())
                            .generation(event.getGeneration())
                            .eventId(event.getEventId())
                            .timestamp(task.getStartedAt())
                            .build(),
                    null
            );
        }
        recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                .workflowId(event.getWorkflowId())
                .taskId(task.getId())
                .executionId(executionOptional.map(WorkflowExecution::getId).orElse(null))
                .taskName(task.getName())
                .generation(event.getGeneration())
                .eventId(event.getEventId())
                .eventType("TASK_STARTED")
                .eventCategory("TASK")
                .sourceService("execution-service")
                .actorType("WORKER")
                .previousState(TaskStatus.PENDING.name())
                .newState(TaskStatus.RUNNING.name())
                .outcome("INFO")
                .message("Task started execution: " + task.getName())
                .build());

        log.info("Task {} marked RUNNING", task.getName());
        }
    }

    @KafkaListener(
            topics = "task-completed",
            groupId = "orchestrator-service",
            properties = {
                    "spring.json.value.default.type=com.orynx.orchestrator.execution.event.TaskCompletedEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    @Transactional
    public void consumeTaskCompleted(TaskCompletedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Received null or malformed TaskCompletedEvent. Ignoring.");
            return;
        }
        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                event.getWorkflowId(), null, event.getGeneration(), "TASK_COMPLETED", event.getEventId())) {
        log.info(
                "Task Completed -> Workflow: {}, Task: {}, Success: {}, gen={}",
                event.getWorkflowName(),
                event.getTaskName(),
                event.isSuccess(),
                event.getGeneration()
        );

        Optional<WorkflowTask> taskOptional = findTask(event.getWorkflowId(), event.getTaskKey(), event.getExecutionOrder());

        if (taskOptional.isEmpty()) {
            log.warn(
                    "Task not found for workflow {} order {}",
                    event.getWorkflowId(),
                    event.getExecutionOrder()
            );
            return;
        }

        Optional<Workflow> workflowOptional = workflowRepository.findById(event.getWorkflowId());
        WorkflowStatus wfStatus = workflowOptional.map(Workflow::getStatus).orElse(null);

        Optional<WorkflowExecution> executionOptional = resolveExecution(event.getWorkflowId(), event.getExecutionId());

        WorkflowExecution execution = executionOptional.orElse(null);
        if (execution != null && entityManager != null) {
            // Detach so Hibernate dirty-checking never flushes a full-row UPDATE with stale
            // execution.status over a concurrent PAUSED/COMPLETED commit on another Kafka topic.
            entityManager.detach(execution);
        }
        WorkflowTask task = taskOptional.get();

        WorkflowStatus effectiveStatus = execution != null ? execution.getStatus() : wfStatus;
        if (effectiveStatus == WorkflowStatus.CANCELLED) {
            log.info("Execution/Workflow {} is CANCELLED. Suppressing late task-completed event for order {}.",
                    event.getWorkflowId(), event.getExecutionOrder());
            return;
        }

        if (effectiveStatus == WorkflowStatus.COMPLETED || effectiveStatus == WorkflowStatus.FAILED) {
            boolean exactMatchingGen = execution != null
                    && event.getGeneration() != null
                    && execution.getExecutionGeneration() != null
                    && Objects.equals(event.getGeneration(), execution.getExecutionGeneration());
            boolean taskUnsettled = task.getStatus() == TaskStatus.PENDING || task.getStatus() == TaskStatus.RUNNING;
            if (!exactMatchingGen || !taskUnsettled) {
                log.info("Workflow {} is in terminal state {}. Suppressing late task-completed event for order {} (eventGen={}, activeGen={}, taskStatus={}).",
                        event.getWorkflowId(), wfStatus, event.getExecutionOrder(),
                        event.getGeneration(), execution != null ? execution.getExecutionGeneration() : null, task.getStatus());
                return;
            }
            log.info("Workflow {} is already {} (gen={}); settling late matching-generation task-completed for {} (currentTaskStatus={}).",
                    event.getWorkflowId(), wfStatus, event.getGeneration(), task.getName(), task.getStatus());
        } else if (execution != null) {
            Long beforeGen = execution.getExecutionGeneration();
            if (isStaleGeneration(execution, event.getGeneration(), event.getWorkflowId(), "task-completed")) {
                return;
            }
            if (!Objects.equals(beforeGen, execution.getExecutionGeneration()) && execution.getId() != null) {
                workflowExecutionRepository.advanceExecutionGenerationIfHigher(
                        execution.getId(), execution.getExecutionGeneration());
            }
        }

        TaskStatus targetStatus;
        if (event.isSkipped()) {
            targetStatus = TaskStatus.SKIPPED;
        } else if (event.isCancelled()) {
            targetStatus = TaskStatus.CANCELLED;
        } else {
            targetStatus = event.isSuccess() ? TaskStatus.COMPLETED : TaskStatus.FAILED;
        }

        String sanitizedErr = null;
        if (event.getErrorMessage() != null && !event.getErrorMessage().isBlank()) {
            String redacted = com.orynx.orchestrator.common.observability.ObservabilitySanitizer
                    .redactSensitiveText(event.getErrorMessage());
            sanitizedErr = redacted.length() > 512 ? redacted.substring(0, 512) : redacted;
        }

        int execTaskResult = execution != null
                ? updateExecutionTaskCompleted(execution.getId(), event, targetStatus, sanitizedErr)
                : -1;
        if (execTaskResult == 0) {
            log.info("Execution task {} for execution {} already marked terminal. Suppressing duplicate/regression task-completed update.",
                    task.getName(), execution.getId());
            return;
        }

        if (execTaskResult < 0 && task.getStatus() == TaskStatus.COMPLETED && !event.isSuccess()) {
            log.warn("Task {} for workflow {} is already COMPLETED. Suppressing regression to {}.",
                    task.getName(), event.getWorkflowId(), targetStatus);
            return;
        }

        if (execTaskResult < 0 && task.getStatus() == targetStatus && task.getCompletedAt() != null) {
            log.info("Task {} for workflow {} already marked {}. Suppressing duplicate task-completed update.",
                    task.getName(), event.getWorkflowId(), targetStatus);
        } else {
            task.setStatus(targetStatus);
            task.setCompletedAt(System.currentTimeMillis());
            if (event.getAttempts() > 0) {
                task.setRetryCount(Math.max(0, event.getAttempts() - 1));
            }
            if (event.getOutputJson() != null) {
                task.setOutputJson(event.getOutputJson());
            }
            if (sanitizedErr != null) {
                task.setErrorMessage(sanitizedErr);
            }
            workflowTaskRepository.save(task);
            if (workflowEventPublisher != null) {
                workflowEventPublisher.publishTaskUpdate(
                        com.orynx.orchestrator.workflow.task.dto.TaskExecutionEvent.builder()
                                .workflowId(event.getWorkflowId())
                                .executionId(execution != null ? execution.getId() : null)
                                .taskId(task.getId())
                                .taskName(task.getName())
                                .status(targetStatus.name())
                                .generation(event.getGeneration())
                                .eventId(event.getEventId())
                                .timestamp(task.getCompletedAt())
                                .build(),
                        null
                );
            }
            if (workflowMetrics != null) {
                workflowMetrics.recordTaskExecuted(targetStatus.name());
            }
            String taskEvtType = switch (targetStatus) {
                case COMPLETED -> "TASK_COMPLETED";
                case FAILED -> "TASK_FAILED";
                case SKIPPED -> "TASK_SKIPPED";
                case CANCELLED -> "TASK_CANCELLED";
                default -> "TASK_UPDATED";
            };
            String taskOutcome = switch (targetStatus) {
                case COMPLETED -> "SUCCESS";
                case FAILED -> "FAILURE";
                case CANCELLED -> "CANCELLED";
                case SKIPPED -> "INFO";
                default -> "INFO";
            };
            String completedAgentKey = resolveAgentKey(event.getAgentKey(), task.getAgentKey());
            java.util.Map<String, Object> completedMeta = null;
            if (event.getAttempts() > 1 || completedAgentKey != null) {
                completedMeta = new java.util.LinkedHashMap<>();
                if (event.getAttempts() > 1) {
                    completedMeta.put("attempts", event.getAttempts());
                    completedMeta.put("retried", true);
                }
                if (completedAgentKey != null) {
                    completedMeta.put("agentKey", completedAgentKey);
                }
            }
            recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(event.getWorkflowId())
                    .taskId(task.getId())
                    .executionId(execution != null ? execution.getId() : null)
                    .taskName(task.getName())
                    .generation(event.getGeneration())
                    .eventId(event.getEventId())
                    .eventType(taskEvtType)
                    .eventCategory("TASK")
                    .sourceService("execution-service")
                    .actorType(completedAgentKey != null ? "AGENT" : "WORKER")
                    .previousState(TaskStatus.RUNNING.name())
                    .newState(targetStatus.name())
                    .outcome(taskOutcome)
                    .attemptNumber(event.getAttempts() > 0 ? event.getAttempts() : 1)
                    .errorCode(targetStatus == TaskStatus.FAILED ? "TASK_EXECUTION_FAILED" : null)
                    .message(targetStatus == TaskStatus.FAILED && task.getErrorMessage() != null
                            ? task.getErrorMessage()
                            : "Task " + task.getName() + " transitioned to " + targetStatus)
                    .metadata(completedMeta)
                    .build());
            if (targetStatus == TaskStatus.SKIPPED && event.getSkipReason() != null && !event.getSkipReason().isBlank()) {
                String safeSkipReason = switch (event.getSkipReason().trim().toUpperCase(java.util.Locale.ROOT)) {
                    case "BRANCH_SKIPPED", "DEPENDENCY_SKIPPED", "DEPENDENCY_FAILED" -> event.getSkipReason().trim().toUpperCase(java.util.Locale.ROOT);
                    default -> "UNKNOWN";
                };
                log.info("Task {} marked SKIPPED (skipReason={})", task.getName(), safeSkipReason);
            } else {
                log.info("Task {} marked {}", task.getName(), task.getStatus());
            }
        }

        if (event.isSuccess()) {
            if (execution != null) {
                if (execution.getStatus() != WorkflowStatus.CANCELLED
                        && execution.getStatus() != WorkflowStatus.COMPLETED
                        && execution.getStatus() != WorkflowStatus.FAILED) {
                    Integer candidateWatermark = computeSafeWatermark(
                            event.getWorkflowId(), execution.getId(), task, event.getExecutionOrder());
                    if (candidateWatermark != null
                            && (execution.getLastCompletedExecutionOrder() == null
                            || candidateWatermark > execution.getLastCompletedExecutionOrder())) {
                        execution.setLastCompletedExecutionOrder(candidateWatermark);
                        if (execution.getId() != null) {
                            workflowExecutionRepository.advanceLastCompletedExecutionOrder(
                                    execution.getId(), candidateWatermark);
                        }
                        log.info(
                                "Workflow {} last completed execution order watermark updated to {}",
                                event.getWorkflowId(),
                                candidateWatermark
                        );
                    }
                }
            } else {
                log.warn("Execution record not found for workflow {}", event.getWorkflowId());
            }
            if (targetStatus == TaskStatus.COMPLETED && execution != null) {
                if (taskMemoryWriteBackService != null) {
                    try {
                        taskMemoryWriteBackService.applyWriteBacks(workflowOptional.orElse(null), execution, task, event);
                    } catch (Exception ex) {
                        log.warn("Non-fatal error applying task memory write-backs for workflow {} task {}: {}",
                                event.getWorkflowId(), task.getTaskKey(), ex.getMessage());
                    }
                }
                emitAgentHandoffsIfApplicable(workflowOptional.orElse(null), execution, task, event);
            }
        }
        }
    }

    @KafkaListener(
            topics = "workflow-completed",
            groupId = "orchestrator-service",
            properties = {
                    "spring.json.value.default.type=com.orynx.orchestrator.execution.event.WorkflowCompletedEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    @Transactional
    public void consumeWorkflowCompleted(WorkflowCompletedEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Received null or malformed WorkflowCompletedEvent. Ignoring.");
            return;
        }
        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                event.getWorkflowId(), null, event.getGeneration(), "WORKFLOW_COMPLETED", event.getEventId())) {
        log.info(
                "Workflow Completed -> {} (success={}, gen={})",
                event.getWorkflowName(),
                event.isSuccess(),
                event.getGeneration()
        );

        Optional<Workflow> workflowOptional = workflowRepository
                .findByIdForUpdate(event.getWorkflowId())
                .or(() -> workflowRepository.findById(event.getWorkflowId()));

        if (workflowOptional.isEmpty()) {
            log.warn("Workflow {} not found", event.getWorkflowId());
            return;
        }

        Workflow workflow = workflowOptional.get();

        Optional<WorkflowExecution> executionOptional = resolveExecution(event.getWorkflowId(), event.getExecutionId());
        WorkflowExecution execution = executionOptional.orElse(null);
        if (execution != null && entityManager != null) {
            // Detach so Hibernate dirty-checking never flushes a stale lastCompletedExecutionOrder
            // over a concurrent task-completed watermark advancement.
            entityManager.detach(execution);
        }

        if (execution != null) {
            Long beforeGen = execution.getExecutionGeneration();
            if (isStaleGeneration(execution, event.getGeneration(), workflow.getId(), "workflow-completed")) {
                return;
            }
            if (!Objects.equals(beforeGen, execution.getExecutionGeneration()) && execution.getId() != null) {
                workflowExecutionRepository.advanceExecutionGenerationIfHigher(
                        execution.getId(), execution.getExecutionGeneration());
            }
        }

        WorkflowStatus targetStatus = event.isSuccess()
                ? WorkflowStatus.COMPLETED
                : WorkflowStatus.FAILED;

        if (execution != null) {
            if (execution.getStatus() == WorkflowStatus.CANCELLED
                    || execution.getStatus() == WorkflowStatus.COMPLETED
                    || execution.getStatus() == WorkflowStatus.FAILED
                    || execution.getStatus() == WorkflowStatus.PAUSED) {
                log.info("Execution {} for workflow {} is already in state {}. Suppressing duplicate/late workflow-completed event.",
                        execution.getId(), workflow.getName(), execution.getStatus());
                return;
            }
        } else {
            if (workflow.getStatus() == WorkflowStatus.CANCELLED
                    || workflow.getStatus() == WorkflowStatus.COMPLETED
                    || workflow.getStatus() == WorkflowStatus.FAILED
                    || workflow.getStatus() == WorkflowStatus.PAUSED) {
                log.info("Workflow {} is in state {}. Suppressing late workflow-completed event.",
                        workflow.getName(), workflow.getStatus());
                return;
            }
        }

        if (execution != null) {
            long completedAt = System.currentTimeMillis();
            execution.setStatus(targetStatus);
            execution.setCompletedAt(completedAt);
            if (execution.getStartedAt() != null) {
                execution.setDurationMs(completedAt - execution.getStartedAt());
            }
            if (execution.getId() != null) {
                workflowExecutionRepository.completeExecution(
                        execution.getId(),
                        targetStatus.name(),
                        completedAt,
                        execution.getDurationMs()
                );
            }
        }

        long remainingRunning = workflowExecutionRepository.countByWorkflowIdAndStatusIn(
                workflow.getId(), java.util.List.of(WorkflowStatus.RUNNING)
        );
        long remainingPaused = workflowExecutionRepository.countByWorkflowIdAndStatusIn(
                workflow.getId(), java.util.List.of(WorkflowStatus.PAUSED)
        );
        WorkflowStatus summaryStatus;
        if (remainingRunning > 0) {
            summaryStatus = WorkflowStatus.RUNNING;
        } else if (remainingPaused > 0) {
            summaryStatus = WorkflowStatus.PAUSED;
        } else {
            WorkflowStatus latestStatus = workflowExecutionRepository
                    .findFirstByWorkflowIdOrderByStartedAtDescIdDesc(workflow.getId())
                    .map(WorkflowExecution::getStatus)
                    .orElse(null);
            summaryStatus = latestStatus == WorkflowStatus.FAILED ? WorkflowStatus.FAILED : targetStatus;
        }

        workflow.setStatus(summaryStatus);
        if (remainingRunning == 0 && remainingPaused == 0) {
            workflow.setCompletedAt(System.currentTimeMillis());
        }
        workflowRepository.save(workflow);

        if (workflowAdmissionController != null && remainingRunning == 0) {
            workflowAdmissionController.release(workflow.getId(), workflow.getUserId());
        }

        if (execution != null && execution.getId() != null && httpTriggerExecutionWaiter != null) {
            final Long completedExecId = execution.getId();
            final WorkflowStatus completedStatus = targetStatus;
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                httpTriggerExecutionWaiter.notifyCompleted(completedExecId, completedStatus);
                            }
                        }
                );
            } else {
                httpTriggerExecutionWaiter.notifyCompleted(completedExecId, completedStatus);
            }
        }

        if (targetStatus == WorkflowStatus.COMPLETED
                && execution != null
                && execution.getId() != null
                && workflowChainDispatcher != null) {
            int enqueued = workflowChainDispatcher.enqueueForCompletedParent(workflow, execution);
            if (enqueued > 0
                    && chainAfterCommitWakeup
                    && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                try {
                                    workflowChainDispatcher.pollAndDispatchOnce();
                                } catch (Exception ex) {
                                    log.warn("Post-commit chain dispatch wakeup failed for parent execution {}: {}",
                                            execution.getId(), ex.getMessage());
                                }
                            }
                        }
                );
            }
        }

        log.info(
                "Workflow {} marked {}",
                workflow.getName(),
                workflow.getStatus()
        );

        if (missionLifecycleService != null && workflow.getId() != null
                && (targetStatus == WorkflowStatus.COMPLETED || targetStatus == WorkflowStatus.FAILED)) {
            missionLifecycleService.syncFromWorkflowStatus(
                    workflow.getId(),
                    targetStatus,
                    event.getGeneration(),
                    "Workflow execution " + targetStatus.name().toLowerCase(java.util.Locale.ROOT),
                    event.getEventId()
            );
        }

        recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                .workflowId(workflow.getId())
                .executionId(executionOptional.map(WorkflowExecution::getId).orElse(null))
                .generation(event.getGeneration())
                .eventId(event.getEventId())
                .eventType(targetStatus == WorkflowStatus.COMPLETED ? "WORKFLOW_COMPLETED" : "WORKFLOW_FAILED")
                .eventCategory("WORKFLOW")
                .sourceService("execution-service")
                .actorType("WORKER")
                .previousState(WorkflowStatus.RUNNING.name())
                .newState(targetStatus.name())
                .outcome(targetStatus == WorkflowStatus.COMPLETED ? "SUCCESS" : "FAILURE")
                .errorCode(targetStatus == WorkflowStatus.FAILED ? "WORKFLOW_EXECUTION_FAILED" : null)
                .message("Workflow " + workflow.getName() + " " + targetStatus.name().toLowerCase(java.util.Locale.ROOT))
                .metadata(executionOptional.map(WorkflowExecution::getDurationMs)
                        .map(d -> java.util.Map.<String, Object>of("durationMs", d))
                        .orElse(null))
                .build());

        if (workflowMetrics != null) {
            long dur = executionOptional
                    .map(WorkflowExecution::getDurationMs)
                    .filter(Objects::nonNull)
                    .map(d -> Math.max(0L, d))
                    .orElseGet(() -> (workflow.getStartedAt() != null && workflow.getCompletedAt() != null)
                            ? Math.max(0L, workflow.getCompletedAt() - workflow.getStartedAt())
                            : 0L);
            workflowMetrics.recordWorkflowCompleted(workflow.getStatus().name(), dur);
        }

        if (workflowEventPublisher != null) {
            Long gen = executionOptional.map(WorkflowExecution::getExecutionGeneration).orElse(event.getGeneration());
            workflowEventPublisher.publishWorkflowUpdate(WorkflowExecutionEvent.builder()
                    .workflowId(workflow.getId())
                    .executionId(executionOptional.map(WorkflowExecution::getId).orElse(event.getExecutionId()))
                    .workflowName(workflow.getName())
                    .status(workflow.getStatus().name())
                    .userId(workflow.getUserId())
                    .generation(gen)
                    .timestamp(System.currentTimeMillis())
                    .eventId(UUID.randomUUID().toString())
                    .build());
        }
        }
    }

    @KafkaListener(
            topics = "workflow-execution-paused",
            groupId = "orchestrator-service",
            properties = {
                    "spring.json.value.default.type=com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    @Transactional
    public void consumeWorkflowExecutionPaused(
            WorkflowExecutionPausedEvent event
    ) {
        if (event == null || event.getWorkflowId() == null) {
            log.warn("Received null or malformed WorkflowExecutionPausedEvent. Ignoring.");
            return;
        }
        try (WorkflowTracingHelper.MdcScope ignored = WorkflowTracingHelper.scopedWorkflowLifecycle(
                event.getWorkflowId(), null, event.getGeneration(), "WORKFLOW_PAUSED", event.getEventId())) {
        log.info(
                "Workflow Execution Paused -> Id: {}, Workflow: {}, Last Completed Task: {}, gen={}",
                event.getWorkflowId(),
                event.getWorkflowName(),
                event.getLastCompletedExecutionOrder(),
                event.getGeneration()
        );

        Optional<WorkflowExecution> executionOptional = resolveExecution(event.getWorkflowId(), event.getExecutionId());

        if (executionOptional.isEmpty()) {
            log.warn("Execution not found for workflow {}", event.getWorkflowId());
            return;
        }

        WorkflowExecution execution = executionOptional.get();

        if (isStaleGeneration(execution, event.getGeneration(), event.getWorkflowId(), "workflow-execution-paused")) {
            return;
        }

        if (execution.getStatus() == WorkflowStatus.CANCELLED) {
            log.info(
                    "Execution {} is in terminal state CANCELLED. Suppressing late pause event.",
                    execution.getId()
            );
            return;
        }

        if (execution.getStatus() == WorkflowStatus.COMPLETED
                || execution.getStatus() == WorkflowStatus.FAILED) {
            log.info(
                    "Execution {} is in terminal state {}. Suppressing late pause event.",
                    execution.getId(),
                    execution.getStatus()
            );
            return;
        }

        execution.setStatus(WorkflowStatus.PAUSED);

        if (event.getLastCompletedExecutionOrder() != null) {
            if (execution.getLastCompletedExecutionOrder() == null ||
                    event.getLastCompletedExecutionOrder() > execution.getLastCompletedExecutionOrder()) {
                execution.setLastCompletedExecutionOrder(
                        event.getLastCompletedExecutionOrder()
                );
            }
        }

        workflowExecutionRepository.save(execution);

        long remainingRunning = workflowExecutionRepository.countByWorkflowIdAndStatusIn(
                event.getWorkflowId(), java.util.List.of(WorkflowStatus.RUNNING));
        Optional<Workflow> wfOpt = workflowRepository.findByIdForUpdate(event.getWorkflowId())
                .or(() -> workflowRepository.findById(event.getWorkflowId()));
        wfOpt.ifPresent(wf -> {
            wf.setStatus(remainingRunning > 0 ? WorkflowStatus.RUNNING : WorkflowStatus.PAUSED);
            workflowRepository.save(wf);
            if (workflowAdmissionController != null && remainingRunning == 0) {
                workflowAdmissionController.release(wf.getId(), wf.getUserId());
            }
            if (missionLifecycleService != null && wf.getStatus() == WorkflowStatus.PAUSED) {
                missionLifecycleService.syncFromWorkflowStatus(
                        wf.getId(),
                        WorkflowStatus.PAUSED,
                        event.getGeneration(),
                        "Workflow execution paused",
                        event.getEventId()
                );
            }
        });

        // Step 61: Idempotently materialize durable human_waits for declarative HUMAN_WAIT DAG nodes
        if (event.getHumanWaits() != null && !event.getHumanWaits().isEmpty()
                && humanWaitService != null && wfOpt.isPresent()) {
            Workflow wf = wfOpt.get();
            for (WorkflowExecutionPausedEvent.HumanWaitSpec waitSpec : event.getHumanWaits()) {
                humanWaitService.createWaitFromDagNode(wf.getUserId(), wf.getId(), execution.getId(), waitSpec);
            }
        }

        log.info(
                "Workflow execution {} marked PAUSED",
                execution.getId()
        );
        }
    }

    /**
     * Computes a safe scalar watermark for presentation / legacy linear compatibility.
     * For DAG workflows (where tasks carry explicit dependsOnJson), only advances the watermark
     * to the highest contiguous completed executionOrder prefix so an out-of-order parallel sibling
     * never implies lower-order tasks are complete.
     */
    private Integer computeSafeWatermark(Long workflowId, Long executionId, WorkflowTask completedTask, Integer eventOrder) {
        if (completedTask != null && completedTask.getDependsOnJson() != null) {
            if (workflowExecutionTaskRepository != null && executionId != null) {
                java.util.List<WorkflowExecutionTask> execTasks =
                        workflowExecutionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(executionId);
                if (execTasks != null && !execTasks.isEmpty()) {
                    Integer contiguous = null;
                    for (WorkflowExecutionTask t : execTasks) {
                        boolean isCompleted = t.getStatus() == TaskStatus.COMPLETED
                                || (completedTask.getTaskKey() != null && completedTask.getTaskKey().equals(t.getTaskKey()));
                        if (!isCompleted) {
                            break;
                        }
                        if (t.getExecutionOrder() != null) {
                            contiguous = t.getExecutionOrder();
                        }
                    }
                    return contiguous;
                }
            }
            java.util.List<WorkflowTask> allTasks =
                    workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(workflowId);
            if (allTasks != null && !allTasks.isEmpty()) {
                Integer contiguous = null;
                for (WorkflowTask t : allTasks) {
                    boolean isCompleted = t.getStatus() == TaskStatus.COMPLETED
                            || (completedTask.getId() != null && completedTask.getId().equals(t.getId()))
                            || (completedTask.getTaskKey() != null && completedTask.getTaskKey().equals(t.getTaskKey()));
                    if (!isCompleted) {
                        break;
                    }
                    if (t.getExecutionOrder() != null) {
                        contiguous = t.getExecutionOrder();
                    }
                }
                return contiguous;
            }
        }
        return eventOrder;
    }

    private Optional<WorkflowTask> findTask(Long workflowId, String taskKey, Integer executionOrder) {
        if (taskKey != null && !taskKey.isBlank()) {
            Optional<WorkflowTask> byKey = workflowTaskRepository.findByWorkflowIdAndTaskKey(workflowId, taskKey);
            if (byKey.isPresent()) {
                return byKey;
            }
        }
        if (executionOrder != null) {
            return workflowTaskRepository.findByWorkflowIdAndExecutionOrder(workflowId, executionOrder);
        }
        return Optional.empty();
    }

    private boolean isStaleGeneration(
            WorkflowExecution execution,
            Long eventGeneration,
            Long workflowId,
            String eventType
    ) {
        if (execution == null || eventGeneration == null) {
            return false;
        }
        Long currentGen = execution.getExecutionGeneration();
        if (currentGen == null) {
            execution.setExecutionGeneration(eventGeneration);
            return false;
        }
        if (eventGeneration < currentGen) {
            log.warn("Suppressing stale {} event for workflow {}: eventGen={} < activeExecutionGen={}",
                    eventType, workflowId, eventGeneration, currentGen);
            recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest.builder()
                    .workflowId(workflowId)
                    .executionId(execution.getId())
                    .generation(eventGeneration)
                    .eventType("EXECUTION_FENCING_REJECTED")
                    .eventCategory("EXECUTION")
                    .sourceService("orchestrator-service")
                    .actorType("SYSTEM")
                    .outcome("WARNING")
                    .message("Rejected stale " + eventType + " event (eventGen=" + eventGeneration + " < activeGen=" + currentGen + ")")
                    .metadata(java.util.Map.of("eventGen", eventGeneration, "activeGen", currentGen, "rejectedType", eventType))
                    .build());
            return true;
        }
        if (eventGeneration > currentGen) {
            execution.setExecutionGeneration(eventGeneration);
        }
        return false;
    }

    private String resolveAgentKey(String eventAgentKey, String taskAgentKey) {
        if (eventAgentKey != null && !eventAgentKey.isBlank()) {
            return eventAgentKey.trim();
        }
        if (taskAgentKey != null && !taskAgentKey.isBlank()) {
            return taskAgentKey.trim();
        }
        return null;
    }

    /**
     * Step 65: Atomically persists durable agent_messages handoff records and enqueues
     * AgentMessageEvent records to the transactional outbox (keyed by executionId) for
     * valid transitions from an agent-assigned completed task to agent-assigned downstream tasks.
     */
    private void emitAgentHandoffsIfApplicable(
            Workflow workflow,
            WorkflowExecution execution,
            WorkflowTask sourceTask,
            TaskCompletedEvent event
    ) {
        if (agentMessageRepository == null || workflowExecutionTaskRepository == null
                || execution == null || execution.getId() == null) {
            return;
        }
        Long userId = workflow != null ? workflow.getUserId() : null;
        if (userId == null) {
            return;
        }
        String sourceTaskKey = (event.getTaskKey() != null && !event.getTaskKey().isBlank())
                ? event.getTaskKey().trim()
                : sourceTask.getTaskKey();
        if (sourceTaskKey == null || sourceTaskKey.isBlank()) {
            return;
        }

        java.util.List<WorkflowExecutionTask> execTasks =
                workflowExecutionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(execution.getId());
        if (execTasks == null || execTasks.isEmpty()) {
            return;
        }

        String sourceAgentKey = resolveAgentKey(event.getAgentKey(), sourceTask.getAgentKey());
        if (sourceAgentKey == null) {
            for (WorkflowExecutionTask et : execTasks) {
                if (sourceTaskKey.equals(et.getTaskKey()) && et.getAgentKey() != null && !et.getAgentKey().isBlank()) {
                    sourceAgentKey = et.getAgentKey().trim();
                    break;
                }
            }
        }
        if (sourceAgentKey == null) {
            return;
        }

        long generation = event.getGeneration() != null
                ? event.getGeneration()
                : (execution.getExecutionGeneration() != null ? execution.getExecutionGeneration() : 1L);
        Object redactedOutput = parseRedactedOutput(event.getOutputJson());
        java.util.Set<String> involvedAgentKeys = new java.util.LinkedHashSet<>();
        involvedAgentKeys.add(sourceAgentKey);
        for (WorkflowExecutionTask candidate : execTasks) {
            if (candidate.getAgentKey() != null && !candidate.getAgentKey().isBlank()
                    && !sourceTaskKey.equals(candidate.getTaskKey())) {
                java.util.List<String> deps = parseDependsOnJson(candidate.getDependsOnJson());
                if (deps.contains(sourceTaskKey)) {
                    involvedAgentKeys.add(candidate.getAgentKey().trim());
                }
            }
        }
        java.util.Map<String, String> agentRoles = resolveAgentRoles(userId, involvedAgentKeys);
        String sourceTaskType = sourceTask != null ? sourceTask.getTaskType() : null;
        if (sourceTaskType == null || sourceTaskType.isBlank()) {
            for (WorkflowExecutionTask et : execTasks) {
                if (sourceTaskKey.equals(et.getTaskKey()) && et.getTaskType() != null && !et.getTaskType().isBlank()) {
                    sourceTaskType = et.getTaskType().trim();
                    break;
                }
            }
        }
        String rawCorr = org.slf4j.MDC.get(com.orynx.orchestrator.common.observability.KafkaTraceContextPropagator.MDC_CORRELATION_ID);
        String correlationId = (rawCorr != null && !rawCorr.isBlank())
                ? (rawCorr.length() > 128 ? rawCorr.substring(0, 128) : rawCorr)
                : null;
        long now = System.currentTimeMillis();

        for (WorkflowExecutionTask candidate : execTasks) {
            if (candidate.getAgentKey() == null || candidate.getAgentKey().isBlank()) {
                continue;
            }
            if (sourceTaskKey.equals(candidate.getTaskKey())) {
                continue;
            }
            java.util.List<String> deps = parseDependsOnJson(candidate.getDependsOnJson());
            if (!deps.contains(sourceTaskKey)) {
                continue;
            }

            String targetAgentKey = candidate.getAgentKey().trim();
            String sanitizedPayload = buildStructuredHandoffPayload(
                    sourceAgentKey,
                    agentRoles.get(sourceAgentKey),
                    targetAgentKey,
                    agentRoles.get(targetAgentKey),
                    sourceTaskKey,
                    sourceTaskType,
                    candidate.getTaskKey(),
                    candidate.getTaskType(),
                    redactedOutput
            );
            String idempotencyKey = "exec:" + execution.getId()
                    + ":gen:" + generation
                    + ":from:" + sourceTaskKey
                    + ":to:" + candidate.getTaskKey();

            int inserted = agentMessageRepository.insertIfAbsent(
                    userId,
                    event.getWorkflowId(),
                    execution.getId(),
                    generation,
                    sourceAgentKey,
                    targetAgentKey,
                    sourceTaskKey,
                    candidate.getTaskKey(),
                    com.orynx.orchestrator.agent.AgentMessage.TYPE_HANDOFF,
                    sanitizedPayload,
                    correlationId,
                    idempotencyKey,
                    now
            );

            if (inserted > 0) {
                if (outboxWriter != null && outboxWriter.isWriteEnabled()) {
                    com.orynx.orchestrator.agent.AgentMessageEvent handoffEvent =
                            com.orynx.orchestrator.agent.AgentMessageEvent.builder()
                                    .eventId("agent-msg:" + idempotencyKey)
                                    .userId(userId)
                                    .workflowId(event.getWorkflowId())
                                    .executionId(execution.getId())
                                    .generation(generation)
                                    .fromAgentKey(sourceAgentKey)
                                    .toAgentKey(targetAgentKey)
                                    .sourceTaskKey(sourceTaskKey)
                                    .targetTaskKey(candidate.getTaskKey())
                                    .messageType(com.orynx.orchestrator.agent.AgentMessage.TYPE_HANDOFF)
                                    .payloadJson(sanitizedPayload)
                                    .correlationId(correlationId)
                                    .idempotencyKey(idempotencyKey)
                                    .timestamp(now)
                                    .build();
                    outboxWriter.enqueue(
                            handoffEvent.getEventId(),
                            event.getWorkflowId(),
                            com.orynx.orchestrator.outbox.OutboxWriter.AGGREGATE_TYPE_AGENT_MESSAGE,
                            "agent-exec:" + execution.getId(),
                            String.valueOf(execution.getId()),
                            com.orynx.orchestrator.agent.AgentMessageEvent.EVENT_TYPE,
                            com.orynx.orchestrator.agent.AgentMessageEvent.TOPIC,
                            handoffEvent
                    );
                }
                if (workflowEventPublisher != null) {
                    final String resolvedSourceAgentKey = sourceAgentKey;
                    final String resolvedSanitizedPayload = sanitizedPayload;
                    com.orynx.orchestrator.agent.dto.AgentMessageResponse streamResponse =
                            agentMessageRepository.findByIdempotencyKey(idempotencyKey)
                                    .map(com.orynx.orchestrator.agent.dto.AgentMessageResponse::fromEntity)
                                    .orElseGet(() -> com.orynx.orchestrator.agent.dto.AgentMessageResponse.builder()
                                            .workflowId(event.getWorkflowId())
                                            .executionId(execution.getId())
                                            .generation(generation)
                                            .fromAgentKey(resolvedSourceAgentKey)
                                            .toAgentKey(targetAgentKey)
                                            .sourceTaskKey(sourceTaskKey)
                                            .targetTaskKey(candidate.getTaskKey())
                                            .messageType(com.orynx.orchestrator.agent.AgentMessage.TYPE_HANDOFF)
                                            .payloadJson(resolvedSanitizedPayload)
                                            .correlationId(correlationId)
                                            .idempotencyKey(idempotencyKey)
                                            .createdAt(now)
                                            .build());
                    workflowEventPublisher.publishAgentMessage(userId, streamResponse);
                }
                log.info("Recorded durable agent handoff: executionId={}, {}({}) -> {}({})",
                        execution.getId(), sourceAgentKey, sourceTaskKey, targetAgentKey, candidate.getTaskKey());
            }
        }
    }

    private java.util.Map<String, String> resolveAgentRoles(Long userId, java.util.Collection<String> agentKeys) {
        if (agentRepository == null || userId == null || agentKeys == null || agentKeys.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        java.util.List<com.orynx.orchestrator.agent.Agent> agents =
                agentRepository.findByUserIdAndAgentKeyIn(userId, agentKeys);
        if (agents == null || agents.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        java.util.Map<String, String> roles = new java.util.LinkedHashMap<>();
        for (com.orynx.orchestrator.agent.Agent agent : agents) {
            if (agent != null && agent.getAgentKey() != null && agent.getRole() != null && !agent.getRole().isBlank()) {
                roles.put(agent.getAgentKey().trim(), agent.getRole().trim());
            }
        }
        return roles;
    }

    private Object parseRedactedOutput(String rawOutputJson) {
        if (rawOutputJson == null || rawOutputJson.isBlank()) {
            return null;
        }
        String redacted = com.orynx.orchestrator.common.observability.ObservabilitySanitizer
                .redactSensitiveText(rawOutputJson);
        try {
            return handoffDepsMapper.readValue(redacted, Object.class);
        } catch (Exception ignored) {
            return redacted;
        }
    }

    private String buildStructuredHandoffPayload(
            String fromAgentKey,
            String fromRole,
            String toAgentKey,
            String toRole,
            String sourceTaskKey,
            String sourceTaskType,
            String targetTaskKey,
            String targetTaskType,
            Object output
    ) {
        java.util.Map<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("schemaVersion", 1);
        envelope.put("fromAgentKey", fromAgentKey);
        envelope.put("fromRole", fromRole);
        envelope.put("toAgentKey", toAgentKey);
        envelope.put("toRole", toRole);
        envelope.put("sourceTaskKey", sourceTaskKey);
        envelope.put("sourceTaskType", sourceTaskType);
        envelope.put("targetTaskKey", targetTaskKey);
        envelope.put("targetTaskType", targetTaskType);
        envelope.put("selfHandoff", Objects.equals(fromAgentKey, toAgentKey));
        envelope.put("output", output);

        try {
            String json = handoffDepsMapper.writeValueAsString(envelope);
            if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_HANDOFF_PAYLOAD_BYTES) {
                return json;
            }
            String serializedOutput = output != null
                    ? (output instanceof String s ? s : handoffDepsMapper.writeValueAsString(output))
                    : "";
            java.util.Map<String, Object> truncatedOutput = new java.util.LinkedHashMap<>();
            truncatedOutput.put("truncated", true);
            truncatedOutput.put("preview", "");
            envelope.put("output", truncatedOutput);
            int overheadBytes = handoffDepsMapper.writeValueAsString(envelope)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            int budget = Math.max(0, MAX_HANDOFF_PAYLOAD_BYTES - overheadBytes);
            String candidatePreview = truncateUtf8ToMaxBytes(serializedOutput, budget);
            truncatedOutput.put("preview", candidatePreview);
            String bounded = handoffDepsMapper.writeValueAsString(envelope);
            if (bounded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_HANDOFF_PAYLOAD_BYTES) {
                return bounded;
            }
            // JSON escaping (e.g., quotes/newlines) expanded serialized size; binary-search max valid preview
            int low = 0;
            int high = candidatePreview.length();
            String bestBounded = null;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                int safeMid = (mid > 0 && mid < candidatePreview.length()
                        && Character.isLowSurrogate(candidatePreview.charAt(mid))) ? mid - 1 : mid;
                truncatedOutput.put("preview", candidatePreview.substring(0, safeMid));
                String attempt = handoffDepsMapper.writeValueAsString(envelope);
                if (attempt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_HANDOFF_PAYLOAD_BYTES) {
                    bestBounded = attempt;
                    low = mid + 1;
                } else {
                    high = mid - 1;
                }
            }
            if (bestBounded != null) {
                return bestBounded;
            }
            envelope.put("output", java.util.Map.of("truncated", true));
            return handoffDepsMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            log.warn("Failed to serialize structured handoff envelope from {} to {}: {}",
                    sourceTaskKey, targetTaskKey, e.getMessage());
            return null;
        }
    }

    private static String truncateUtf8ToMaxBytes(String text, int maxBytes) {
        if (text == null || maxBytes <= 0) {
            return "";
        }
        byte[] utf8 = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (utf8.length <= maxBytes) {
            return text;
        }
        int byteCount = 0;
        int endOffset = 0;
        while (endOffset < text.length()) {
            int cp = text.codePointAt(endOffset);
            int cpLen = Character.charCount(cp);
            int cpBytes = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (byteCount + cpBytes > maxBytes) {
                break;
            }
            byteCount += cpBytes;
            endOffset += cpLen;
        }
        return text.substring(0, endOffset);
    }

    private java.util.List<String> parseDependsOnJson(String dependsOnJson) {
        if (dependsOnJson == null || dependsOnJson.isBlank()) {
            return java.util.List.of();
        }
        try {
            return handoffDepsMapper.readValue(
                    dependsOnJson,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {}
            );
        } catch (Exception ex) {
            return java.util.List.of();
        }
    }

    private void recordConsumerEvent(com.orynx.orchestrator.workflow.event.WorkflowEventRecorder.RecordRequest req) {
        if (workflowEventRecorder != null) {
            workflowEventRecorder.record(req);
        }
    }

    private Optional<WorkflowExecution> resolveExecution(Long workflowId, Long executionId) {
        if (executionId != null) {
            return workflowExecutionRepository.findByIdAndWorkflowId(executionId, workflowId);
        }
        return workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDescIdDesc(workflowId)
                .or(() -> workflowExecutionRepository.findFirstByWorkflowIdOrderByStartedAtDesc(workflowId));
    }

    private int updateExecutionTaskStarted(Long executionId, String taskKey, Integer executionOrder) {
        if (workflowExecutionTaskRepository == null || executionId == null) {
            return -1;
        }
        Optional<WorkflowExecutionTask> opt = (taskKey != null && !taskKey.isBlank())
                ? workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(executionId, taskKey)
                : Optional.empty();
        if (opt.isEmpty() && executionOrder != null) {
            opt = workflowExecutionTaskRepository.findByExecutionIdAndExecutionOrder(executionId, executionOrder);
        }
        if (opt.isEmpty()) {
            return -1;
        }
        WorkflowExecutionTask et = opt.get();
        if (et.getStatus() == TaskStatus.PENDING || et.getStatus() == TaskStatus.RETRYING) {
            et.setStatus(TaskStatus.RUNNING);
            et.setStartedAt(System.currentTimeMillis());
            workflowExecutionTaskRepository.save(et);
            return 1;
        }
        return 0;
    }

    private int updateExecutionTaskCompleted(
            Long executionId,
            TaskCompletedEvent event,
            TaskStatus targetStatus,
            String sanitizedErrorMessage
    ) {
        if (workflowExecutionTaskRepository == null || executionId == null) {
            return -1;
        }
        Optional<WorkflowExecutionTask> opt = (event.getTaskKey() != null && !event.getTaskKey().isBlank())
                ? workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(executionId, event.getTaskKey())
                : Optional.empty();
        if (opt.isEmpty() && event.getExecutionOrder() != null) {
            opt = workflowExecutionTaskRepository.findByExecutionIdAndExecutionOrder(executionId, event.getExecutionOrder());
        }
        if (opt.isEmpty()) {
            return -1;
        }
        WorkflowExecutionTask et = opt.get();
        if (et.getStatus() == TaskStatus.COMPLETED && !event.isSuccess()) {
            return 0;
        }
        if (et.getStatus() == targetStatus && et.getCompletedAt() != null) {
            return 0;
        }
        et.setStatus(targetStatus);
        et.setCompletedAt(System.currentTimeMillis());
        if (event.getAttempts() > 0) {
            et.setRetryCount(Math.max(0, event.getAttempts() - 1));
        }
        if (event.getOutputJson() != null) {
            et.setOutputJson(event.getOutputJson());
        }
        if (sanitizedErrorMessage != null) {
            et.setErrorMessage(sanitizedErrorMessage);
        }
        workflowExecutionTaskRepository.save(et);
        return 1;
    }
}
