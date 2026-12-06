package com.orynx.orchestrator.workflow;

import com.orynx.orchestrator.agent.dto.AgentMessageResponse;
import com.orynx.orchestrator.workflow.dto.WorkflowRealtimeEvent;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionEvent;
import com.orynx.orchestrator.workflow.task.TaskEventProducer;
import com.orynx.orchestrator.workflow.task.dto.TaskExecutionEvent;
import io.opentelemetry.context.Context;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Service
@Slf4j
public class WorkflowEventPublisher {

    private final SimpMessagingTemplate messagingTemplate;
    private final WorkflowRepository workflowRepository;

    @Autowired(required = false)
    private WorkflowEventProducer workflowEventProducer;

    @Autowired(required = false)
    private TaskEventProducer taskEventProducer;

    @Value("${orynx.realtime.kafka-publish.enabled:true}")
    private boolean kafkaPublishEnabled = true;

    private final AtomicLong droppedKafkaNotificationCount = new AtomicLong(0);
    private final ThreadPoolExecutor defaultKafkaPublishExecutor = createKafkaPublishExecutor(1, 2, 256, droppedKafkaNotificationCount);
    private Executor kafkaPublishExecutor = defaultKafkaPublishExecutor;

    static ThreadPoolExecutor createKafkaPublishExecutor(int corePoolSize, int maxPoolSize, int queueCapacity, AtomicLong dropCounter) {
        RejectedExecutionHandler loggingHandler = (r, pool) -> {
            if (pool.isShutdown()) {
                long drops = dropCounter.incrementAndGet();
                log.warn("Dropped realtime Kafka notification because publisher executor is shut down (totalDropped={})", drops);
                return;
            }
            Runnable dropped = pool.getQueue().poll();
            if (dropped != null) {
                long drops = dropCounter.incrementAndGet();
                log.warn("Realtime Kafka notification queue full (capacity={}); evicted oldest queued event (totalDropped={})",
                        queueCapacity, drops);
            }
            if (!pool.isShutdown() && !pool.getQueue().offer(r)) {
                long drops = dropCounter.incrementAndGet();
                log.warn("Dropped realtime Kafka notification after queue saturation (capacity={}, totalDropped={})",
                        queueCapacity, drops);
            }
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                r -> {
                    Thread t = new Thread(r, "realtime-kafka-pub");
                    t.setDaemon(true);
                    return t;
                },
                loggingHandler
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public long getDroppedKafkaNotificationCount() {
        return droppedKafkaNotificationCount.get();
    }

    @PreDestroy
    public void shutdownKafkaPublishExecutor() {
        defaultKafkaPublishExecutor.shutdown();
        try {
            if (!defaultKafkaPublishExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                int remaining = defaultKafkaPublishExecutor.shutdownNow().size();
                if (remaining > 0) {
                    log.warn("Forced shutdown of realtime Kafka publish executor with {} queued task(s) discarded", remaining);
                }
            }
        } catch (InterruptedException ex) {
            defaultKafkaPublishExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void setKafkaPublishExecutor(Executor kafkaPublishExecutor) {
        this.kafkaPublishExecutor = kafkaPublishExecutor != null ? kafkaPublishExecutor : Runnable::run;
    }

    public WorkflowEventPublisher(SimpMessagingTemplate messagingTemplate) {
        this(messagingTemplate, null);
    }

    @Autowired
    public WorkflowEventPublisher(
            SimpMessagingTemplate messagingTemplate,
            WorkflowRepository workflowRepository
    ) {
        this.messagingTemplate = messagingTemplate;
        this.workflowRepository = workflowRepository;
    }

    public void setWorkflowEventProducer(WorkflowEventProducer workflowEventProducer) {
        this.workflowEventProducer = workflowEventProducer;
    }

    public void setTaskEventProducer(TaskEventProducer taskEventProducer) {
        this.taskEventProducer = taskEventProducer;
    }

    public void setKafkaPublishEnabled(boolean kafkaPublishEnabled) {
        this.kafkaPublishEnabled = kafkaPublishEnabled;
    }

    public void publishWorkflowUpdate(WorkflowExecutionEvent event) {
        if (event == null || event.getWorkflowId() == null) {
            return;
        }
        if (event.getTimestamp() == null) {
            event.setTimestamp(System.currentTimeMillis());
        }
        if (event.getEventId() == null || event.getEventId().isBlank()) {
            event.setEventId(UUID.randomUUID().toString());
        }

        Long ownerUserId = event.getUserId();
        if (ownerUserId == null && workflowRepository != null) {
            ownerUserId = workflowRepository.findById(event.getWorkflowId())
                    .map(Workflow::getUserId)
                    .orElse(null);
        }
        final Long resolvedOwnerUserId = ownerUserId;
        Runnable sendTask = () -> {
            if (messagingTemplate != null) {
                messagingTemplate.convertAndSend(
                        "/topic/workflows/" + event.getWorkflowId(),
                        event
                );
                if (resolvedOwnerUserId != null) {
                    messagingTemplate.convertAndSendToUser(
                            String.valueOf(resolvedOwnerUserId),
                            "/queue/workflows",
                            event
                    );
                }
            }
            if (kafkaPublishEnabled && workflowEventProducer != null) {
                WorkflowRealtimeEvent kafkaEvent = WorkflowRealtimeEvent.builder()
                        .workflowId(event.getWorkflowId())
                        .executionId(event.getExecutionId())
                        .workflowName(event.getWorkflowName())
                        .status(event.getStatus())
                        .generation(event.getGeneration())
                        .timestamp(event.getTimestamp())
                        .eventId(event.getEventId())
                        .userId(resolvedOwnerUserId)
                        .build();
                dispatchKafkaAsync(() -> workflowEventProducer.publishWorkflowEvent(kafkaEvent));
            }
        };

        // Step 33A: Defer ephemeral STOMP notifications until after DB commit so clients
        // never observe rolled-back workflow states.
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendTask.run();
                }
            });
        } else {
            sendTask.run();
        }
    }

    /**
     * Publishes a task execution notification to {@code task-execution-events} after DB commit
     * so {@code realtime-service} can fan out task updates to authorized STOMP subscribers.
     */
    public void publishTaskUpdate(TaskExecutionEvent event, Long ownerUserId) {
        if (event == null || event.getWorkflowId() == null) {
            return;
        }
        if (event.getTimestamp() == null) {
            event.setTimestamp(System.currentTimeMillis());
        }
        if (event.getEventId() == null || event.getEventId().isBlank()) {
            event.setEventId(UUID.randomUUID().toString());
        }
        Long resolvedOwner = ownerUserId != null ? ownerUserId : event.getUserId();
        if (resolvedOwner == null && workflowRepository != null) {
            resolvedOwner = workflowRepository.findById(event.getWorkflowId())
                    .map(Workflow::getUserId)
                    .orElse(null);
        }
        final Long finalOwnerUserId = resolvedOwner;
        Runnable sendTask = () -> {
            if (kafkaPublishEnabled && taskEventProducer != null) {
                TaskExecutionEvent kafkaEvent = TaskExecutionEvent.builder()
                        .workflowId(event.getWorkflowId())
                        .executionId(event.getExecutionId())
                        .taskId(event.getTaskId())
                        .taskName(event.getTaskName())
                        .status(event.getStatus())
                        .generation(event.getGeneration())
                        .eventId(event.getEventId())
                        .timestamp(event.getTimestamp())
                        .userId(finalOwnerUserId)
                        .build();
                dispatchKafkaAsync(() -> taskEventProducer.publishTaskEvent(kafkaEvent));
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendTask.run();
                }
            });
        } else {
            sendTask.run();
        }
    }

    private void dispatchKafkaAsync(Runnable task) {
        Context otelContext = Context.current();
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        Runnable wrapped = otelContext.wrap(() -> {
            Map<String, String> prev = MDC.getCopyOfContextMap();
            if (callerMdc != null) {
                MDC.setContextMap(callerMdc);
            } else {
                MDC.clear();
            }
            try {
                task.run();
            } finally {
                if (prev == null || prev.isEmpty()) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(prev);
                }
            }
        });
        kafkaPublishExecutor.execute(wrapped);
    }

    /**
     * Step 67: Streams a sanitized {@link AgentMessageResponse} handoff over STOMP to
     * tenant-authorized workflow and user destinations, deferred until after DB commit
     * so rolled-back handoffs are never emitted.
     */
    public void publishAgentMessage(Long ownerUserId, AgentMessageResponse message) {
        if (message == null || message.getWorkflowId() == null) {
            return;
        }
        Long resolvedOwner = ownerUserId;
        if (resolvedOwner == null && workflowRepository != null) {
            resolvedOwner = workflowRepository.findById(message.getWorkflowId())
                    .map(Workflow::getUserId)
                    .orElse(null);
        }
        final Long finalOwnerUserId = resolvedOwner;
        Runnable sendTask = () -> {
            messagingTemplate.convertAndSend(
                    "/topic/workflows/" + message.getWorkflowId() + "/agent-messages",
                    message
            );
            if (finalOwnerUserId != null) {
                messagingTemplate.convertAndSendToUser(
                        String.valueOf(finalOwnerUserId),
                        "/queue/agent-messages",
                        message
                );
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendTask.run();
                }
            });
        } else {
            sendTask.run();
        }
    }
}
