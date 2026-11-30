package com.orynx.orchestrator.workflow.event;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "execution_events",
        indexes = {
                @Index(name = "idx_execution_events_wf_ts", columnList = "workflow_id, timestamp, id"),
                @Index(name = "idx_execution_events_wf_task_id", columnList = "workflow_id, task_id, id"),
                @Index(name = "idx_execution_events_wf_task_name", columnList = "workflow_id, task_name, id"),
                @Index(name = "idx_execution_events_wf_event_id", columnList = "workflow_id, event_id"),
                @Index(name = "idx_execution_events_wf_type", columnList = "workflow_id, event_type, timestamp, id"),
                @Index(name = "idx_execution_events_wf_cat", columnList = "workflow_id, event_category, timestamp, id"),
                @Index(name = "idx_execution_events_wf_exec", columnList = "workflow_id, execution_id, timestamp, id")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExecutionEvent {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long workflowId;

    private Long taskId;

    private String taskName;

    private String status;

    private Long timestamp;

    private Long generation;

    private String eventId;

    // Step 40: Structured append-only audit & timeline fields
    private Long executionId;

    @Column(length = 64)
    private String eventType;

    @Column(length = 32)
    private String eventCategory;

    @Column(length = 64)
    private String sourceService;

    @Column(length = 32)
    private String actorType;

    @Column(length = 128)
    private String actorId;

    @Column(length = 64)
    private String previousState;

    @Column(length = 64)
    private String newState;

    @Column(length = 32)
    private String outcome;

    @Column(length = 128)
    private String correlationId;

    @Column(length = 128)
    private String causationId;

    private Integer attemptNumber;

    @Column(length = 64)
    private String errorCode;

    @Column(length = 512)
    private String message;

    @Column(columnDefinition = "TEXT")
    private String metadataJson;

    @Column(length = 32)
    private String traceId;

    @Column(length = 16)
    private String spanId;

    @Builder.Default
    @Column(nullable = false)
    private Integer schemaVersion = 1;
}
