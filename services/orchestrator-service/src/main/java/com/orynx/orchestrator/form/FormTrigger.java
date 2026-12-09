package com.orynx.orchestrator.form;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "form_triggers",
        indexes = {
                @Index(name = "idx_form_triggers_user", columnList = "user_id, id"),
                @Index(name = "idx_form_triggers_workflow", columnList = "workflow_id")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_form_triggers_key", columnNames = "form_key")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class FormTrigger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(name = "form_key", nullable = false, length = 64)
    private String formKey;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "fields_json", nullable = false, columnDefinition = "TEXT")
    private String fieldsJson;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "created_at", nullable = false)
    private long createdAt;

    @Column(name = "updated_at", nullable = false)
    private long updatedAt;
}
