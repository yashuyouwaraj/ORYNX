package com.orynx.orchestrator.workflow;

import com.orynx.orchestrator.agent.dto.AgentMessageResponse;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

@Service
public class WorkflowEventPublisher {

    private final SimpMessagingTemplate messagingTemplate;
    private final WorkflowRepository workflowRepository;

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
