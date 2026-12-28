package com.orynx.orchestrator.hitl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.event.dto.WorkflowExecutionPausedEvent;
import com.orynx.orchestrator.execution.ExecutionInputValidator;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.hitl.dto.CreateHumanWaitRequest;
import com.orynx.orchestrator.hitl.dto.HumanWaitResponse;
import com.orynx.orchestrator.hitl.dto.RespondHumanWaitRequest;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.criteria.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
public class HumanWaitService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final long MIN_TIMEOUT_SECONDS = 10L;
    private static final long MAX_TIMEOUT_SECONDS = 30L * 24L * 3600L;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "id", "createdAt", "updatedAt", "expiresAt", "status", "waitType"
    );

    private final HumanWaitRepository humanWaitRepository;
    private final WorkflowExecutionRepository workflowExecutionRepository;
    private final WorkflowService workflowService;
    private final MeterRegistry meterRegistry;
    private final TransactionTemplate requiresNewTx;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired(required = false)
    private WorkflowExecutionTaskRepository workflowExecutionTaskRepository;

    @Autowired
    public HumanWaitService(
            HumanWaitRepository humanWaitRepository,
            WorkflowExecutionRepository workflowExecutionRepository,
            WorkflowService workflowService,
            PlatformTransactionManager transactionManager,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.humanWaitRepository = humanWaitRepository;
        this.workflowExecutionRepository = workflowExecutionRepository;
        this.workflowService = workflowService;
        this.meterRegistry = meterRegistry;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional
    public HumanWaitResponse createWait(CreateHumanWaitRequest request) {
        Long userId = requireCurrentUserId();
        return createWaitForUser(request, userId);
    }

    @Transactional
    public HumanWaitResponse createWaitForUser(CreateHumanWaitRequest request, Long userId) {
        if (request == null || request.getWorkflowId() == null || request.getExecutionId() == null) {
            throw new HumanWaitValidationException("workflowId and executionId are required");
        }
        // Acquire workflow lock before checking execution state so wait creation serializes
        // with pauseExecution / resumeExecution / cancelExecution (consistent lock order: workflows -> human_waits)
        workflowService.getWorkflowForUpdate(request.getWorkflowId(), userId);

        WorkflowExecution execution = workflowExecutionRepository
                .findByIdAndWorkflowId(request.getExecutionId(), request.getWorkflowId())
                .orElseThrow(() -> new HumanWaitNotFoundException(
                        "Execution " + request.getExecutionId() + " not found for workflow " + request.getWorkflowId()));

        if (execution.getStatus() != WorkflowStatus.RUNNING && execution.getStatus() != WorkflowStatus.PAUSED) {
            throw new HumanWaitConflictException(
                    "Cannot create human wait for execution " + execution.getId() + " in state " + execution.getStatus());
        }

        String prompt = request.getPrompt() != null ? request.getPrompt().trim() : "";
        if (prompt.isEmpty()) {
            throw new HumanWaitValidationException("prompt must not be blank");
        }

        String taskKey = (request.getTaskKey() != null && !request.getTaskKey().isBlank())
                ? validateToken(request.getTaskKey(), "taskKey")
                : null;

        String expectedSignal = null;
        if (request.getWaitType() == HumanWaitType.SIGNAL) {
            if (request.getExpectedSignalName() == null || request.getExpectedSignalName().isBlank()) {
                throw new HumanWaitValidationException("expectedSignalName is required when waitType is SIGNAL");
            }
            expectedSignal = validateToken(request.getExpectedSignalName(), "expectedSignalName").toLowerCase(Locale.ROOT);
        } else if (request.getExpectedSignalName() != null && !request.getExpectedSignalName().isBlank()) {
            throw new HumanWaitValidationException("expectedSignalName is only allowed when waitType is SIGNAL");
        }

        long now = System.currentTimeMillis();
        Long expiresAt = null;
        if (request.getTimeoutSeconds() != null) {
            long sec = request.getTimeoutSeconds();
            if (sec < MIN_TIMEOUT_SECONDS || sec > MAX_TIMEOUT_SECONDS) {
                throw new HumanWaitValidationException(
                        "timeoutSeconds must be between " + MIN_TIMEOUT_SECONDS + " and " + MAX_TIMEOUT_SECONDS);
            }
            expiresAt = now + (sec * 1000L);
        }

        // Pause the execution atomically so the DAG does not advance past the wait
        if (execution.getStatus() == WorkflowStatus.RUNNING) {
            workflowService.pauseExecution(request.getWorkflowId(), request.getExecutionId(), userId);
        }

        HumanWait entity = HumanWait.builder()
                .userId(userId)
                .workflowId(request.getWorkflowId())
                .executionId(request.getExecutionId())
                .taskKey(taskKey)
                .waitType(request.getWaitType())
                .prompt(prompt)
                .expectedSignalName(expectedSignal)
                .status(HumanWaitStatus.PENDING)
                .expiresAt(expiresAt)
                .resumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED)
                .createdAt(now)
                .updatedAt(now)
                .build();

        try {
            HumanWait saved = humanWaitRepository.saveAndFlush(entity);
            recordMetric("created", request.getWaitType().name().toLowerCase(Locale.ROOT));
            log.info("Created durable human wait: waitId={}, executionId={}, workflowId={}, waitType={}",
                    saved.getId(), saved.getExecutionId(), saved.getWorkflowId(), saved.getWaitType());
            return HumanWaitResponse.fromEntity(saved);
        } catch (DataIntegrityViolationException ex) {
            throw new HumanWaitConflictException(
                    "An active PENDING human wait already exists for execution " + request.getExecutionId()
                            + (taskKey != null ? " taskKey '" + taskKey + "'" : ""));
        }
    }

    /**
     * Step 61/63: Atomically and idempotently creates a durable PENDING human wait requested by
     * a declarative HUMAN_WAIT DAG node via WorkflowExecutionPausedEvent.
     * Participates in the caller's transaction (PROPAGATION_REQUIRED) using PostgreSQL
     * ON CONFLICT DO NOTHING so the PENDING wait becomes visible atomically with
     * WorkflowExecution.status = PAUSED (preventing premature-visibility races where a client
     * approves a wait before PAUSED commits) while never aborting the transaction on duplicate delivery.
     */
    @Transactional
    public Optional<HumanWaitResponse> createWaitFromDagNode(
            Long userId,
            Long workflowId,
            Long executionId,
            WorkflowExecutionPausedEvent.HumanWaitSpec spec
    ) {
        if (userId == null || workflowId == null || executionId == null || spec == null) {
            return Optional.empty();
        }
        String taskKey = (spec.getTaskKey() != null && !spec.getTaskKey().isBlank())
                ? validateToken(spec.getTaskKey(), "taskKey")
                : null;
        if (spec.getWaitType() == null || spec.getWaitType().isBlank()) {
            log.warn("Ignoring malformed DAG HumanWaitSpec without waitType for execution={} taskKey={}", executionId, taskKey);
            return Optional.empty();
        }
        HumanWaitType waitType;
        try {
            waitType = HumanWaitType.valueOf(spec.getWaitType().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warn("Ignoring unsupported DAG HumanWaitSpec waitType={} for execution={} taskKey={}",
                    spec.getWaitType(), executionId, taskKey);
            return Optional.empty();
        }

        String prompt = (spec.getPrompt() != null && !spec.getPrompt().isBlank())
                ? spec.getPrompt().trim()
                : "Approval required";
        if (prompt.length() > 1000) {
            prompt = prompt.substring(0, 1000);
        }

        String expectedSignal = null;
        if (waitType == HumanWaitType.SIGNAL) {
            if (spec.getExpectedSignalName() == null || spec.getExpectedSignalName().isBlank()) {
                log.warn("Ignoring DAG SIGNAL HumanWaitSpec missing expectedSignalName for execution={} taskKey={}",
                        executionId, taskKey);
                return Optional.empty();
            }
            expectedSignal = validateToken(spec.getExpectedSignalName(), "expectedSignalName").toLowerCase(Locale.ROOT);
        }

        long now = System.currentTimeMillis();
        Long expiresAt = null;
        if (spec.getTimeoutSeconds() != null) {
            long sec = spec.getTimeoutSeconds();
            if (sec >= MIN_TIMEOUT_SECONDS && sec <= MAX_TIMEOUT_SECONDS) {
                expiresAt = now + (sec * 1000L);
            }
        }

        if (taskKey != null && workflowExecutionTaskRepository != null) {
            Optional<WorkflowExecutionTask> taskOpt =
                    workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(executionId, taskKey);
            if (taskOpt.isPresent() && (taskOpt.get().getStatus() == TaskStatus.COMPLETED
                    || taskOpt.get().getStatus() == TaskStatus.CANCELLED)) {
                log.info("Skipping DAG human wait creation for already-settled task: executionId={}, taskKey={}, taskStatus={}",
                        executionId, taskKey, taskOpt.get().getStatus());
                return Optional.empty();
            }
        }

        int inserted = humanWaitRepository.insertPendingIfAbsent(
                userId,
                workflowId,
                executionId,
                taskKey,
                waitType.name(),
                prompt,
                expectedSignal,
                expiresAt,
                now
        );
        if (inserted > 0) {
            recordMetric("created", waitType.name().toLowerCase(Locale.ROOT));
            log.info("Created DAG-native durable human wait: executionId={}, workflowId={}, taskKey={}, waitType={}",
                    executionId, workflowId, taskKey, waitType);
        } else {
            log.info("Duplicate DAG human wait creation ignored idempotently: executionId={}, taskKey={}",
                    executionId, taskKey);
        }
        if (taskKey != null) {
            return humanWaitRepository.findByExecutionIdAndTaskKeyAndStatus(executionId, taskKey, HumanWaitStatus.PENDING)
                    .map(HumanWaitResponse::fromEntity);
        }
        return Optional.empty();
    }

    @Transactional(readOnly = true)
    public Page<HumanWaitResponse> listWaits(HumanWaitStatus status, Long executionId, Pageable pageable) {
        Long userId = requireCurrentUserId();
        int page = pageable != null ? Math.max(0, pageable.getPageNumber()) : 0;
        int size = pageable != null ? Math.min(MAX_PAGE_SIZE, Math.max(1, pageable.getPageSize())) : 20;
        Sort sort = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"));
        if (pageable != null && pageable.getSort().isSorted()) {
            for (Sort.Order order : pageable.getSort()) {
                if (!ALLOWED_SORT_FIELDS.contains(order.getProperty())) {
                    throw new HumanWaitValidationException("Unsupported sort property: " + order.getProperty());
                }
            }
            sort = pageable.getSort();
        }
        Pageable bounded = PageRequest.of(page, size, sort);

        Specification<HumanWait> spec = (root, cq, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), userId));
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (executionId != null) {
                predicates.add(cb.equal(root.get("executionId"), executionId));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        return humanWaitRepository.findAll(spec, bounded).map(HumanWaitResponse::fromEntity);
    }

    @Transactional(readOnly = true)
    public HumanWaitResponse getWait(Long waitId) {
        Long userId = requireCurrentUserId();
        HumanWait wait = humanWaitRepository.findByIdAndUserId(waitId, userId)
                .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));
        return HumanWaitResponse.fromEntity(wait);
    }

    public HumanWaitResponse respondToWait(Long waitId, RespondHumanWaitRequest request) {
        Long userId = requireCurrentUserId();
        String userEmail = UserContext.getEmail();
        if (request == null) {
            throw new HumanWaitValidationException("Request body is required");
        }

        // Phase 1: Atomically lock, validate, and durably commit the human decision
        HumanWait committed = requiresNewTx.execute(tx -> {
            HumanWait wait = humanWaitRepository.findByIdAndUserIdForUpdate(waitId, userId)
                    .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));

            if (request.getExecutionId() != null && !request.getExecutionId().equals(wait.getExecutionId())) {
                throw new HumanWaitValidationException(
                        "executionId " + request.getExecutionId() + " does not match wait executionId " + wait.getExecutionId());
            }

            if (wait.getStatus().isTerminal()) {
                recordMetric("duplicate_response", wait.getStatus().name().toLowerCase(Locale.ROOT));
                throw new HumanWaitConflictException(
                        "Human wait " + waitId + " is already in terminal state " + wait.getStatus());
            }

            long now = System.currentTimeMillis();
            if (wait.getExpiresAt() != null && now >= wait.getExpiresAt()) {
                wait.setStatus(HumanWaitStatus.TIMED_OUT);
                wait.setResumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED);
                wait.setUpdatedAt(now);
                humanWaitRepository.saveAndFlush(wait);
                markExecutionTaskCancelled(wait.getExecutionId(), wait.getTaskKey(), "Human wait timed out", now);
                recordMetric("timed_out", wait.getWaitType().name().toLowerCase(Locale.ROOT));
                return wait;
            }

            String serializedPayload;
            try {
                serializedPayload = ExecutionInputValidator.validateAndSerialize(request.getPayload());
            } catch (IllegalArgumentException ex) {
                throw new HumanWaitValidationException(ex.getMessage());
            }

            String comment = (request.getComment() != null && !request.getComment().isBlank())
                    ? request.getComment().trim()
                    : null;

            HumanWaitStatus targetStatus;
            if (wait.getWaitType() == HumanWaitType.APPROVAL) {
                if (request.getDecision() == null) {
                    throw new HumanWaitValidationException("decision (APPROVE or REJECT) is required for APPROVAL wait");
                }
                if (request.getSignalName() != null && !request.getSignalName().isBlank()) {
                    throw new HumanWaitValidationException("signalName is not allowed for APPROVAL wait");
                }
                targetStatus = request.getDecision() == ApprovalDecision.APPROVE
                        ? HumanWaitStatus.APPROVED
                        : HumanWaitStatus.REJECTED;
            } else {
                if (request.getDecision() != null) {
                    throw new HumanWaitValidationException("decision is not allowed for SIGNAL wait");
                }
                if (request.getSignalName() == null || request.getSignalName().isBlank()) {
                    throw new HumanWaitValidationException("signalName is required for SIGNAL wait");
                }
                String providedSignal = validateToken(request.getSignalName(), "signalName").toLowerCase(Locale.ROOT);
                if (!providedSignal.equals(wait.getExpectedSignalName())) {
                    throw new HumanWaitValidationException(
                            "signalName '" + providedSignal + "' does not match expectedSignalName '" + wait.getExpectedSignalName() + "'");
                }
                targetStatus = HumanWaitStatus.SIGNALLED;
            }

            Map<String, Object> existingBinding = extractServerHttpBinding(wait.getDecisionPayloadJson());
            String finalPayloadJson = existingBinding != null
                    ? mergeDecisionWithServerBinding(existingBinding, request.getPayload(), targetStatus, request.getDecision())
                    : serializedPayload;

            wait.setStatus(targetStatus);
            wait.setDecisionPayloadJson(finalPayloadJson);
            wait.setDecisionComment(comment);
            wait.setRespondedByUserId(userId);
            wait.setRespondedByEmail(userEmail);
            wait.setRespondedAt(now);
            wait.setUpdatedAt(now);
            HumanWait persisted = humanWaitRepository.saveAndFlush(wait);
            if (targetStatus == HumanWaitStatus.APPROVED || targetStatus == HumanWaitStatus.SIGNALLED) {
                if (existingBinding == null) {
                    String taskOutputJson = buildTaskOutputJson(
                            persisted, targetStatus, request.getDecision(), request.getPayload(), comment, userId, userEmail);
                    markExecutionTaskCompleted(persisted.getExecutionId(), persisted.getTaskKey(), taskOutputJson, now);
                } else {
                    log.info("Preserved server-bound HTTP_CALL approval without marking task COMPLETED: waitId={}, executionId={}, taskKey={}",
                            persisted.getId(), persisted.getExecutionId(), persisted.getTaskKey());
                }
            } else if (targetStatus == HumanWaitStatus.REJECTED) {
                String reason = comment != null ? "Human wait rejected: " + comment : "Human wait rejected";
                markExecutionTaskCancelled(persisted.getExecutionId(), persisted.getTaskKey(), reason, now);
            }
            return persisted;
        });

        if (committed == null) {
            throw new IllegalStateException("Failed to persist human wait response");
        }

        if (committed.getStatus() == HumanWaitStatus.TIMED_OUT) {
            cancelExecutionSafely(committed.getWorkflowId(), committed.getExecutionId(), userId);
            throw new HumanWaitConflictException("Human wait " + waitId + " has timed out");
        }

        if (committed.getStatus() == HumanWaitStatus.REJECTED) {
            cancelExecutionSafely(committed.getWorkflowId(), committed.getExecutionId(), userId);
            recordMetric("rejected", committed.getWaitType().name().toLowerCase(Locale.ROOT));
            log.info("Human wait rejected and execution cancelled: waitId={}, executionId={}, respondedBy={}",
                    waitId, committed.getExecutionId(), userId);
            return HumanWaitResponse.fromEntity(committed);
        }

        // Phase 2: Resume execution via transactional outbox if no other PENDING waits remain
        boolean remainingPending = humanWaitRepository.existsByExecutionIdAndStatus(
                committed.getExecutionId(), HumanWaitStatus.PENDING);
        HumanWait result = remainingPending
                ? committed
                : dispatchResumeForWait(committed.getId(), committed.getWorkflowId(), committed.getExecutionId(),
                        committed.getWaitType(), userId, false);

        recordMetric(committed.getStatus().name().toLowerCase(Locale.ROOT), committed.getWaitType().name().toLowerCase(Locale.ROOT));
        return HumanWaitResponse.fromEntity(result);
    }

    public HumanWaitResponse cancelWait(Long waitId) {
        Long userId = requireCurrentUserId();
        // Phase 1: Atomically lock and commit CANCELLED transition in its own TX
        HumanWait cancelled = requiresNewTx.execute(tx -> {
            HumanWait wait = humanWaitRepository.findByIdAndUserIdForUpdate(waitId, userId)
                    .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));

            if (wait.getStatus().isTerminal()) {
                throw new HumanWaitConflictException(
                        "Human wait " + waitId + " is already in terminal state " + wait.getStatus());
            }

            long now = System.currentTimeMillis();
            wait.setStatus(HumanWaitStatus.CANCELLED);
            wait.setResumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED);
            wait.setUpdatedAt(now);
            HumanWait persisted = humanWaitRepository.saveAndFlush(wait);
            markExecutionTaskCancelled(persisted.getExecutionId(), persisted.getTaskKey(), "Human wait cancelled", now);
            return persisted;
        });

        if (cancelled == null) {
            throw new IllegalStateException("Failed to cancel human wait " + waitId);
        }

        // Phase 2: Cancel owning execution in an independent TX so terminal execution states
        // cannot poison the wait cancellation transaction or cause AB-BA lock deadlocks
        cancelExecutionSafely(cancelled.getWorkflowId(), cancelled.getExecutionId(), userId);
        recordMetric("cancelled", cancelled.getWaitType().name().toLowerCase(Locale.ROOT));
        return HumanWaitResponse.fromEntity(cancelled);
    }

    public HumanWaitResponse retryResumeDispatch(Long waitId) {
        Long userId = requireCurrentUserId();
        HumanWait wait = humanWaitRepository.findByIdAndUserId(waitId, userId)
                .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));

        if (wait.getStatus() != HumanWaitStatus.APPROVED && wait.getStatus() != HumanWaitStatus.SIGNALLED) {
            throw new HumanWaitConflictException(
                    "Cannot retry resume for wait " + waitId + " in status " + wait.getStatus());
        }
        if (wait.getResumeDispatchStatus() != ResumeDispatchStatus.FAILED) {
            throw new HumanWaitConflictException(
                    "Wait " + waitId + " does not have a FAILED resume dispatch (current: " + wait.getResumeDispatchStatus() + ")");
        }

        HumanWait updated = dispatchResumeForWait(wait.getId(), wait.getWorkflowId(), wait.getExecutionId(),
                wait.getWaitType(), userId, true);
        return HumanWaitResponse.fromEntity(updated);
    }

    public int expireTimedOutWaits(long nowMs, int batchSize) {
        // Phase 1: Atomically claim and commit TIMED_OUT (or SIGNALLED for durable timer WAIT nodes)
        List<HumanWait> expired = requiresNewTx.execute(tx -> {
            List<HumanWait> due = humanWaitRepository.findExpiredPendingForUpdateSkipLocked(nowMs, batchSize);
            for (HumanWait wait : due) {
                boolean isTimerWait = wait.getExpectedSignalName() != null
                        && wait.getExpectedSignalName().startsWith("timer_wait_");
                if (isTimerWait) {
                    wait.setStatus(HumanWaitStatus.SIGNALLED);
                    wait.setResumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED);
                    wait.setRespondedAt(nowMs);
                    wait.setUpdatedAt(nowMs);
                    humanWaitRepository.saveAndFlush(wait);
                    markExecutionTaskCompleted(
                            wait.getExecutionId(),
                            wait.getTaskKey(),
                            "{\"resumedByTimer\":true,\"signal\":\"" + wait.getExpectedSignalName() + "\"}",
                            nowMs
                    );
                } else {
                    wait.setStatus(HumanWaitStatus.TIMED_OUT);
                    wait.setResumeDispatchStatus(ResumeDispatchStatus.NOT_REQUIRED);
                    wait.setUpdatedAt(nowMs);
                    humanWaitRepository.saveAndFlush(wait);
                    markExecutionTaskCancelled(wait.getExecutionId(), wait.getTaskKey(), "Human wait timed out", nowMs);
                }
            }
            return due;
        });

        if (expired == null || expired.isEmpty()) {
            return 0;
        }

        // Phase 2: Resume timer waits or cancel timed-out human waits in independent TXs
        for (HumanWait wait : expired) {
            boolean isTimerWait = wait.getStatus() == HumanWaitStatus.SIGNALLED
                    && wait.getExpectedSignalName() != null
                    && wait.getExpectedSignalName().startsWith("timer_wait_");
            if (isTimerWait) {
                dispatchResumeForWait(
                        wait.getId(),
                        wait.getWorkflowId(),
                        wait.getExecutionId(),
                        wait.getWaitType(),
                        wait.getUserId(),
                        false
                );
                recordMetric("timer_resumed", "signal");
            } else {
                cancelExecutionSafely(wait.getWorkflowId(), wait.getExecutionId(), wait.getUserId());
                recordMetric("timed_out", wait.getWaitType().name().toLowerCase(Locale.ROOT));
            }
        }
        return expired.size();
    }

    private HumanWait dispatchResumeForWait(
            Long waitId,
            Long workflowId,
            Long executionId,
            HumanWaitType waitType,
            Long userId,
            boolean isRetry
    ) {
        try {
            return requiresNewTx.execute(tx -> {
                workflowService.resumeExecution(workflowId, executionId, userId);
                HumanWait locked = humanWaitRepository.findByIdAndUserIdForUpdate(waitId, userId)
                        .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));
                locked.setResumeDispatchStatus(ResumeDispatchStatus.DISPATCHED);
                locked.setResumeFailureReason(null);
                locked.setUpdatedAt(System.currentTimeMillis());
                HumanWait saved = humanWaitRepository.saveAndFlush(locked);
                log.info("Human wait accepted and execution resumed via outbox: waitId={}, executionId={}",
                        waitId, executionId);
                return saved;
            });
        } catch (RuntimeException ex) {
            String safeReason = sanitizeError(ex.getMessage());
            HumanWait updated = requiresNewTx.execute(tx -> {
                HumanWait locked = humanWaitRepository.findByIdAndUserIdForUpdate(waitId, userId)
                        .orElseThrow(() -> new HumanWaitNotFoundException("Human wait not found: " + waitId));
                // Never downgrade an already-DISPATCHED wait back to FAILED (e.g., concurrent retry race)
                if (locked.getResumeDispatchStatus() == ResumeDispatchStatus.DISPATCHED) {
                    return locked;
                }
                locked.setResumeDispatchStatus(ResumeDispatchStatus.FAILED);
                locked.setResumeFailureReason(safeReason);
                locked.setUpdatedAt(System.currentTimeMillis());
                return humanWaitRepository.saveAndFlush(locked);
            });
            if (updated != null && updated.getResumeDispatchStatus() == ResumeDispatchStatus.DISPATCHED) {
                if (isRetry) {
                    throw new HumanWaitConflictException("Wait " + waitId + " resume dispatch already completed");
                }
                return updated;
            }
            recordMetric("resume_failed", waitType.name().toLowerCase(Locale.ROOT));
            log.warn("Human wait response persisted but resume dispatch failed: waitId={}, executionId={}, reason={}",
                    waitId, executionId, safeReason);
            return updated;
        }
    }

    private void markExecutionTaskCompleted(Long executionId, String taskKey, String outputJson, long completedAt) {
        if (workflowExecutionTaskRepository == null || executionId == null || taskKey == null || taskKey.isBlank()) {
            return;
        }
        workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(executionId, taskKey).ifPresent(execTask -> {
            execTask.setStatus(TaskStatus.COMPLETED);
            execTask.setOutputJson(outputJson);
            execTask.setErrorMessage(null);
            execTask.setCompletedAt(completedAt);
            workflowExecutionTaskRepository.save(execTask);
        });
    }

    private void markExecutionTaskCancelled(Long executionId, String taskKey, String errorMessage, long completedAt) {
        if (workflowExecutionTaskRepository == null || executionId == null || taskKey == null || taskKey.isBlank()) {
            return;
        }
        workflowExecutionTaskRepository.findByExecutionIdAndTaskKey(executionId, taskKey).ifPresent(execTask -> {
            if (execTask.getStatus() != TaskStatus.COMPLETED) {
                execTask.setStatus(TaskStatus.CANCELLED);
                execTask.setErrorMessage(sanitizeError(errorMessage));
                execTask.setCompletedAt(completedAt);
                workflowExecutionTaskRepository.save(execTask);
            }
        });
    }

    private String buildTaskOutputJson(
            HumanWait wait,
            HumanWaitStatus targetStatus,
            ApprovalDecision decision,
            Map<String, Object> payload,
            String comment,
            Long userId,
            String userEmail
    ) {
        Map<String, Object> output = new LinkedHashMap<>();
        if (payload != null && !payload.isEmpty()) {
            output.putAll(payload);
        }
        output.putIfAbsent("status", targetStatus.name());
        if (decision != null) {
            output.putIfAbsent("decision", decision.name());
        }
        if (wait.getExpectedSignalName() != null && !wait.getExpectedSignalName().isBlank()) {
            output.putIfAbsent("signalName", wait.getExpectedSignalName());
        }
        if (comment != null && !comment.isBlank()) {
            output.putIfAbsent("comment", comment);
        }
        if (userId != null) {
            output.putIfAbsent("respondedByUserId", userId);
        }
        if (userEmail != null && !userEmail.isBlank()) {
            output.putIfAbsent("respondedByEmail", userEmail);
        }
        try {
            return objectMapper.writeValueAsString(output);
        } catch (Exception ex) {
            log.warn("Failed to serialize human wait task output for waitId={}: {}", wait.getId(), ex.getMessage());
            return wait.getDecisionPayloadJson();
        }
    }

    private Map<String, Object> extractServerHttpBinding(String existingPayloadJson) {
        if (existingPayloadJson == null || existingPayloadJson.isBlank()) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = objectMapper.readValue(existingPayloadJson, Map.class);
            if ("HTTP_CALL".equals(String.valueOf(map.get("approvedOperation")))
                    && map.get("approvedActionHash") != null
                    && !String.valueOf(map.get("approvedActionHash")).isBlank()) {
                return map;
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static final Set<String> RESERVED_HTTP_GOVERNANCE_KEYS = Set.of(
            "approvedOperation", "approvedActionHash", "approvedPolicyVersion",
            "approvedOrgId", "requestedGeneration", "approvalBindingSource",
            "consumedAt", "consumedOperation", "consumedActionHash", "consumedPolicyVersion"
    );

    private String mergeDecisionWithServerBinding(
            Map<String, Object> serverBinding,
            Map<String, Object> userPayload,
            HumanWaitStatus targetStatus,
            ApprovalDecision decision
    ) {
        Map<String, Object> merged = new LinkedHashMap<>();
        // Server-issued binding fields are immutable — user payload cannot overwrite or spoof them.
        for (String key : List.of(
                "approvedOperation", "approvedActionHash", "approvedPolicyVersion",
                "approvedOrgId", "requestedGeneration", "approvalBindingSource")) {
            if (serverBinding.containsKey(key)) {
                merged.put(key, serverBinding.get(key));
            }
        }
        if (userPayload != null && !userPayload.isEmpty()) {
            Map<String, Object> sanitizedDetails = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : userPayload.entrySet()) {
                if (entry.getKey() != null && !RESERVED_HTTP_GOVERNANCE_KEYS.contains(entry.getKey())) {
                    sanitizedDetails.put(entry.getKey(), entry.getValue());
                }
            }
            if (!sanitizedDetails.isEmpty()) {
                merged.put("decisionDetails", sanitizedDetails);
            }
        }
        merged.put("decisionStatus", targetStatus.name());
        if (decision != null) {
            merged.put("decision", decision.name());
        }
        try {
            return objectMapper.writeValueAsString(merged);
        } catch (Exception ex) {
            throw new HumanWaitValidationException("Failed to preserve HTTP_CALL approval binding payload");
        }
    }

    private void cancelExecutionSafely(Long workflowId, Long executionId, Long userId) {
        try {
            workflowService.cancelExecution(workflowId, executionId, userId);
        } catch (RuntimeException ex) {
            log.warn("Failed to cancel execution {} for workflow {} after human wait terminal state: {}",
                    executionId, workflowId, sanitizeError(ex.getMessage()));
        }
    }

    private Long requireCurrentUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required");
        }
        return userId;
    }

    private static String validateToken(String raw, String fieldName) {
        String trimmed = raw.trim();
        if (!TOKEN_PATTERN.matcher(trimmed).matches()) {
            throw new HumanWaitValidationException(fieldName + " must match ^[A-Za-z0-9._-]{2,64}$");
        }
        return trimmed;
    }

    private void recordMetric(String action, String type) {
        if (meterRegistry != null) {
            Counter.builder("orynx.hitl.waits.total")
                    .tag("action", action)
                    .tag("type", type)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Resume dispatch failed";
        }
        String sanitized = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return sanitized.length() > 500 ? sanitized.substring(0, 500) : sanitized;
    }
}
