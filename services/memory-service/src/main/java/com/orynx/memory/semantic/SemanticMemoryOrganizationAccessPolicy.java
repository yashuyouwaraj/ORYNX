package com.orynx.memory.semantic;

import com.orynx.memory.exception.UnauthorizedException;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Centralized fail-closed organization-scoped authorization gate for semantic memory.
 * Layered on top of existing tenant, organization, membership, and ownership verification:
 * the allowlist is an additional restriction and NEVER substitutes for ownership.
 */
@Component
public class SemanticMemoryOrganizationAccessPolicy {

    public enum Operation {
        INDEX_ENQUEUE_UPSERT,
        INDEX_PROCESS_UPSERT,
        INDEX_SCHEDULED,
        INDEX_DELETE,
        SEARCH,
        REINDEX,
        REPLAY_DEAD_LETTER,
        STATUS
    }

    public enum DenialReason {
        NONE,
        FEATURE_DISABLED,
        OPERATION_DISABLED,
        MISSING_USER,
        VERIFIER_UNAVAILABLE,
        ORG_MISSING_OR_AMBIGUOUS,
        ORG_UNAUTHORIZED_OR_INACTIVE,
        ORG_NOT_ALLOWLISTED
    }

    public record AccessDecision(boolean allowed, DenialReason reason, Long authorizedOrgRefId) {}

    private final SemanticMemoryProperties properties;
    private final ScopeOwnershipVerifier defaultOwnershipVerifier;

    @Autowired
    public SemanticMemoryOrganizationAccessPolicy(
            SemanticMemoryProperties properties,
            @Autowired(required = false) ScopeOwnershipVerifier ownershipVerifier
    ) {
        this.properties = properties;
        this.defaultOwnershipVerifier = ownershipVerifier;
    }

    public boolean isOrgAllowlisted(Long orgRefId) {
        return orgRefId != null
                && orgRefId > 0
                && properties.getAllowedOrgRefIdSet().contains(orgRefId);
    }

    public AccessDecision evaluate(
            Operation operation,
            Long userId,
            String orgKey,
            Long assertedOrgRefId,
            String bearerToken
    ) {
        return evaluate(operation, userId, orgKey, assertedOrgRefId, bearerToken, defaultOwnershipVerifier);
    }

    public AccessDecision evaluate(
            Operation operation,
            Long userId,
            String orgKey,
            Long assertedOrgRefId,
            String bearerToken,
            ScopeOwnershipVerifier verifier
    ) {
        if (operation == Operation.INDEX_DELETE) {
            return new AccessDecision(true, DenialReason.NONE, assertedOrgRefId);
        }
        if (operation != Operation.STATUS && !properties.isEnabled()) {
            return new AccessDecision(false, DenialReason.FEATURE_DISABLED, null);
        }
        if (operation == Operation.INDEX_SCHEDULED && !properties.isIndexerEnabled()) {
            return new AccessDecision(false, DenialReason.OPERATION_DISABLED, null);
        }
        if (userId == null || userId <= 0) {
            return new AccessDecision(false, DenialReason.MISSING_USER, null);
        }
        if (verifier == null) {
            return new AccessDecision(false, DenialReason.VERIFIER_UNAVAILABLE, null);
        }
        String normalizedOrgKey = (orgKey == null || orgKey.isBlank()) ? null : orgKey.trim();
        Long resolved;
        try {
            resolved = verifier.resolveAuthorizedOrgRefId(userId, normalizedOrgKey, assertedOrgRefId, bearerToken);
        } catch (UnauthorizedException ex) {
            return new AccessDecision(false, DenialReason.ORG_UNAUTHORIZED_OR_INACTIVE, null);
        }
        if (resolved == null || resolved <= 0) {
            return new AccessDecision(false, DenialReason.ORG_MISSING_OR_AMBIGUOUS, null);
        }
        if (operation != Operation.STATUS && !isOrgAllowlisted(resolved)) {
            return new AccessDecision(false, DenialReason.ORG_NOT_ALLOWLISTED, resolved);
        }
        return new AccessDecision(true, DenialReason.NONE, resolved);
    }

    /**
     * Re-evaluates organization eligibility at background worker execution time.
     * Enforces master feature flag, org consistency between authoritative PG entry and outbox row,
     * current allowlist membership, and live active org + active membership verification.
     */
    public AccessDecision evaluateWorkerUpsert(
            Long userId,
            Long entryOrgRefId,
            Long outboxOrgRefId,
            ScopeOwnershipVerifier verifier
    ) {
        if (!properties.isEnabled()) {
            return new AccessDecision(false, DenialReason.FEATURE_DISABLED, null);
        }
        if (userId == null || userId <= 0) {
            return new AccessDecision(false, DenialReason.MISSING_USER, null);
        }
        if (entryOrgRefId == null || entryOrgRefId <= 0 || !Objects.equals(entryOrgRefId, outboxOrgRefId)) {
            return new AccessDecision(false, DenialReason.ORG_MISSING_OR_AMBIGUOUS, null);
        }
        if (!isOrgAllowlisted(entryOrgRefId)) {
            return new AccessDecision(false, DenialReason.ORG_NOT_ALLOWLISTED, entryOrgRefId);
        }
        if (verifier == null) {
            return new AccessDecision(false, DenialReason.VERIFIER_UNAVAILABLE, null);
        }
        try {
            Long verified = verifier.resolveAuthorizedOrgRefId(userId, null, entryOrgRefId, null);
            if (!Objects.equals(entryOrgRefId, verified)) {
                return new AccessDecision(false, DenialReason.ORG_UNAUTHORIZED_OR_INACTIVE, null);
            }
        } catch (UnauthorizedException ex) {
            return new AccessDecision(false, DenialReason.ORG_UNAUTHORIZED_OR_INACTIVE, null);
        }
        return new AccessDecision(true, DenialReason.NONE, entryOrgRefId);
    }

    /**
     * Enforces authoritative org verification first (so unauthorized/spoofed orgs always fail closed
     * with {@link UnauthorizedException} even while semantic memory is disabled), then enforces
     * feature flags and allowlist membership.
     */
    public Long requireAllowed(
            Operation operation,
            Long userId,
            String orgKey,
            Long assertedOrgRefId,
            String bearerToken,
            ScopeOwnershipVerifier verifier
    ) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated userId is required");
        }
        if (verifier == null) {
            throw new UnauthorizedException("Organization verification unavailable (fail closed)");
        }
        String normalizedOrgKey = (orgKey == null || orgKey.isBlank()) ? null : orgKey.trim();
        Long resolved = verifier.resolveAuthorizedOrgRefId(userId, normalizedOrgKey, assertedOrgRefId, bearerToken);
        if (resolved == null || resolved <= 0) {
            throw new UnauthorizedException("Explicit authorized organization context is required");
        }
        if (!properties.isEnabled()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Semantic memory is disabled");
        }
        if (operation == Operation.INDEX_SCHEDULED && !properties.isIndexerEnabled()) {
            throw new EmbeddingException(EmbeddingException.ErrorCategory.UNAVAILABLE, false,
                    "Semantic memory indexer is disabled");
        }
        if (!isOrgAllowlisted(resolved)) {
            throw new UnauthorizedException("Semantic memory is not enabled for this organization");
        }
        return resolved;
    }
}
