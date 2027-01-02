package com.orynx.memory.semantic;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "memory_vector_outbox")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryVectorOutboxEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 128, unique = true)
    private String eventId;

    @Column(name = "memory_id", nullable = false)
    private Long memoryId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "operation", nullable = false, length = 16)
    private String operation;

    @Column(name = "content_hash", length = 64)
    private String contentHash;

    @Column(name = "status", nullable = false, length = 16)
    @Builder.Default
    private String status = "PENDING";

    @Column(name = "attempts", nullable = false)
    @Builder.Default
    private Integer attempts = 0;

    @Column(name = "next_attempt_at", nullable = false)
    private Long nextAttemptAt;

    @Column(name = "last_error", length = 256)
    private String lastError;

    @Column(name = "failure_classification", length = 24)
    private String failureClassification;

    @Column(name = "dead_lettered_at")
    private Long deadLetteredAt;

    @Column(name = "replayed_at")
    private Long replayedAt;

    @Column(name = "claimed_by", length = 128)
    private String claimedBy;

    @Column(name = "claimed_at")
    private Long claimedAt;

    @Column(name = "lease_expires_at")
    private Long leaseExpiresAt;

    @Column(name = "claim_generation", nullable = false)
    @Builder.Default
    private Long claimGeneration = 0L;

    @Column(name = "created_at", nullable = false)
    private Long createdAt;

    @Column(name = "updated_at", nullable = false)
    private Long updatedAt;
}
