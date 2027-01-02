package com.orynx.orchestrator.artifact;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ArtifactRepository extends JpaRepository<ArtifactEntity, Long> {

    Optional<ArtifactEntity> findByArtifactIdAndDeletedAtIsNull(String artifactId);

    List<ArtifactEntity> findByUserIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(Long userId);

    List<ArtifactEntity> findByUserIdAndOrgRefIdInAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(
            Long userId, Collection<Long> orgRefIds
    );

    List<ArtifactEntity> findByUserIdAndMissionIdAndDeletedAtIsNullOrderByCreatedAtDescIdDesc(
            Long userId, String missionId
    );
}
