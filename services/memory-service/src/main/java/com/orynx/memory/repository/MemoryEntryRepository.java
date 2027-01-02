package com.orynx.memory.repository;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface MemoryEntryRepository extends JpaRepository<MemoryEntry, Long> {

    Optional<MemoryEntry> findByIdAndUserId(Long id, Long userId);

    Optional<MemoryEntry> findByUserIdAndScopeAndScopeKeyAndMemoryKey(
            Long userId,
            MemoryScope scope,
            String scopeKey,
            String memoryKey
    );

    @Query("""
            SELECT e FROM MemoryEntry e
            WHERE e.userId = :userId
              AND (:scope IS NULL OR e.scope = :scope)
              AND (:scopeKey = '' OR e.scopeKey = :scopeKey)
              AND (:sourceAgentKey = '' OR e.sourceAgentKey = :sourceAgentKey)
              AND (:keyPrefix = '' OR LOCATE(:keyPrefix, e.memoryKey) = 1)
              AND (:tagToken = '' OR LOCATE(:tagToken, e.tagsJson) > 0)
              AND (e.expiresAt IS NULL OR e.expiresAt > :now)
            ORDER BY e.updatedAt DESC, e.id DESC
            """)
    Page<MemoryEntry> findActiveFiltered(
            @Param("userId") Long userId,
            @Param("scope") MemoryScope scope,
            @Param("scopeKey") String scopeKey,
            @Param("sourceAgentKey") String sourceAgentKey,
            @Param("keyPrefix") String keyPrefix,
            @Param("tagToken") String tagToken,
            @Param("now") long now,
            Pageable pageable
    );

    @Query("""
            SELECT e FROM MemoryEntry e
            WHERE e.userId = :userId
              AND (e.expiresAt IS NULL OR e.expiresAt > :now)
              AND (
                  (e.scope = com.orynx.memory.domain.MemoryScope.ORG AND e.scopeKey = 'default')
                  OR (e.scope = com.orynx.memory.domain.MemoryScope.WORKFLOW AND e.scopeKey = :workflowScopeKey)
              )
            ORDER BY e.updatedAt DESC, e.id DESC
            """)
    List<MemoryEntry> findActiveForExecutionSnapshot(
            @Param("userId") Long userId,
            @Param("workflowScopeKey") String workflowScopeKey,
            @Param("now") long now
    );

    @Query("""
            SELECT e FROM MemoryEntry e
            WHERE e.userId = :userId
              AND (e.expiresAt IS NULL OR e.expiresAt > :now)
              AND (
                  (e.scope = com.orynx.memory.domain.MemoryScope.ORG AND e.scopeKey = 'default')
                  OR (e.scope = com.orynx.memory.domain.MemoryScope.WORKFLOW AND e.scopeKey = :workflowScopeKey)
                  OR (e.scope = com.orynx.memory.domain.MemoryScope.EXECUTION AND e.scopeKey = :executionScopeKey)
              )
            ORDER BY e.updatedAt DESC, e.id DESC
            """)
    List<MemoryEntry> findActiveForExecutionSnapshotWithExecution(
            @Param("userId") Long userId,
            @Param("workflowScopeKey") String workflowScopeKey,
            @Param("executionScopeKey") String executionScopeKey,
            @Param("now") long now
    );

    @Query("""
            SELECT e FROM MemoryEntry e
            WHERE e.userId = :userId
              AND e.scope = com.orynx.memory.domain.MemoryScope.AGENT
              AND e.scopeKey IN :agentKeys
              AND (e.expiresAt IS NULL OR e.expiresAt > :now)
            ORDER BY e.updatedAt DESC, e.id DESC
            """)
    List<MemoryEntry> findActiveForAgents(
            @Param("userId") Long userId,
            @Param("agentKeys") Collection<String> agentKeys,
            @Param("now") long now
    );

    @Query("""
            SELECT e FROM MemoryEntry e
            WHERE e.userId = :userId
              AND e.orgRefId = :orgRefId
              AND (e.expiresAt IS NULL OR e.expiresAt > :now)
            ORDER BY e.id ASC
            """)
    Page<MemoryEntry> findActiveByUserIdAndOrgRefId(
            @Param("userId") Long userId,
            @Param("orgRefId") Long orgRefId,
            @Param("now") long now,
            Pageable pageable
    );
}
