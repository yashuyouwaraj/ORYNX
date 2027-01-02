package com.orynx.orchestrator.ai.kernel;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(
        name = "mission_reflections",
        uniqueConstraints = @UniqueConstraint(name = "uk_mission_reflections_rid", columnNames = {"reflection_id"})
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MissionReflectionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reflection_id", nullable = false, length = 64, updatable = false)
    private String reflectionId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private Long userId;

    @Column(name = "org_ref_id")
    private Long orgRefId;

    @Column(name = "mission_id", nullable = false, length = 128)
    private String missionId;

    @Column(name = "outcome", nullable = false, length = 32)
    private String outcome;

    @Column(name = "quality_score", nullable = false)
    private double qualityScore;

    @Column(name = "failure_category", length = 64)
    private String failureCategory;

    @Column(name = "summary", nullable = false, columnDefinition = "TEXT")
    private String summary;

    @Column(name = "lessons_json", nullable = false, columnDefinition = "TEXT")
    private String lessonsJson;

    @Column(name = "proposals_json", nullable = false, columnDefinition = "TEXT")
    private String proposalsJson;

    @Column(name = "evidence_refs_json", nullable = false, columnDefinition = "TEXT")
    private String evidenceRefsJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Long createdAt;
}
