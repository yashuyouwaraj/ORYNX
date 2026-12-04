package com.orynx.memory.domain;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "memory_service_entries",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_memory_svc_user_scope_key",
                        columnNames = {"user_id", "scope", "scope_key", "memory_key"}
                )
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "scope", nullable = false, length = 32)
    private MemoryScope scope;

    @Column(name = "scope_key", nullable = false, length = 128)
    private String scopeKey;

    @Column(name = "memory_key", nullable = false, length = 128)
    private String memoryKey;

    @Column(name = "value_json", nullable = false, columnDefinition = "TEXT")
    private String valueJson;

    @Column(name = "tags_json", columnDefinition = "TEXT")
    private String tagsJson;

    @Column(name = "source_agent_key", length = 64)
    private String sourceAgentKey;

    @Column(name = "source_execution_id")
    private Long sourceExecutionId;

    @Column(name = "expires_at")
    private Long expiresAt;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
