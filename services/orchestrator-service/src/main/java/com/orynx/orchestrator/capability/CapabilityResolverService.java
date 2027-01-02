package com.orynx.orchestrator.capability;

import com.orynx.orchestrator.capability.RuntimeCatalogClient.RuntimeInfo;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Dynamic 6-layer resolver: Capability -> Skill -> Tool -> Runtime.
 * Uses actual registered capabilities, skills, and live RuntimeCatalogClient descriptors.
 */
@Service
@RequiredArgsConstructor
public class CapabilityResolverService {

    public record RegisterSkillRequest(
            String skillKey,
            String capabilityKey,
            String version,
            String displayName,
            String toolKey,
            String requiredRuntimeCapability,
            String preferredRuntimeType,
            String riskLevel,
            String metadataJson
    ) {}

    public record ResolveCapabilityRequest(
            String capabilityKey,
            String preferredRuntimeType,
            boolean requireVerifiedIsolation
    ) {}

    public record CapabilityResolutionResponse(
            boolean resolved,
            String capabilityKey,
            String skillKey,
            String toolKey,
            String runtimeId,
            String runtimeType,
            String runtimeStatus,
            boolean isolationVerified,
            boolean requiresHitl,
            List<String> chain,
            String failureReason
    ) {}

    public record CompatibilityEntry(
            String capabilityKey,
            String skillKey,
            String toolKey,
            String requiredRuntimeCapability,
            String matchedRuntimeId,
            String matchedRuntimeType,
            String runtimeStatus,
            boolean available,
            String riskLevel
    ) {}

    private static final Set<String> VALID_RISK = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");

    private final CapabilityRepository capabilityRepository;
    private final CapabilitySkillRepository skillRepository;
    private final RuntimeCatalogClient runtimeCatalogClient;

    @Transactional
    public CapabilitySkillEntity registerSkill(RegisterSkillRequest req) {
        if (req == null || isBlank(req.skillKey()) || isBlank(req.capabilityKey())
                || isBlank(req.version()) || isBlank(req.displayName())
                || isBlank(req.toolKey()) || isBlank(req.requiredRuntimeCapability())) {
            throw new CapabilityValidationException("All required skill fields must be non-blank");
        }
        String skillKey = req.skillKey().trim().toLowerCase(Locale.ROOT);
        String capKey = CapabilitySchemaValidator.normalizeAndValidateKey(req.capabilityKey());
        String version = CapabilitySchemaValidator.normalizeAndValidateVersion(req.version());
        String risk = req.riskLevel() != null && !req.riskLevel().isBlank()
                ? req.riskLevel().trim().toUpperCase(Locale.ROOT)
                : "LOW";
        if (!VALID_RISK.contains(risk)) {
            throw new CapabilityValidationException("Invalid riskLevel: " + risk);
        }
        if (skillRepository.existsBySkillKeyAndVersion(skillKey, version)) {
            throw new CapabilityConflictException("Skill '" + skillKey + "' version '" + version + "' already exists");
        }
        long now = System.currentTimeMillis();
        return skillRepository.save(CapabilitySkillEntity.builder()
                .skillKey(skillKey)
                .capabilityKey(capKey)
                .version(version)
                .displayName(req.displayName().trim())
                .toolKey(req.toolKey().trim().toLowerCase(Locale.ROOT))
                .requiredRuntimeCapability(req.requiredRuntimeCapability().trim().toUpperCase(Locale.ROOT))
                .preferredRuntimeType(isBlank(req.preferredRuntimeType()) ? null : req.preferredRuntimeType().trim().toUpperCase(Locale.ROOT))
                .riskLevel(risk)
                .status("ACTIVE")
                .metadataJson(req.metadataJson())
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    @Transactional(readOnly = true)
    public List<CapabilitySkillEntity> listActiveSkills() {
        return skillRepository.findByStatusOrderByCapabilityKeyAscSkillKeyAsc("ACTIVE");
    }

    @Transactional(readOnly = true)
    public CapabilityResolutionResponse resolve(ResolveCapabilityRequest req, String bearerToken) {
        if (req == null || isBlank(req.capabilityKey())) {
            return new CapabilityResolutionResponse(false, null, null, null, null, null, null,
                    false, false, List.of(), "capabilityKey is required");
        }
        String capKey = req.capabilityKey().trim().toLowerCase(Locale.ROOT);
        List<Capability> activeCaps = capabilityRepository.findByCapabilityKeyAndStatus(capKey, CapabilityStatus.ACTIVE);
        if (activeCaps.isEmpty()) {
            return new CapabilityResolutionResponse(false, capKey, null, null, null, null, null,
                    false, false, List.of(capKey), "No active capability registered for key: " + capKey);
        }

        List<CapabilitySkillEntity> skills = skillRepository.findByCapabilityKeyAndStatusOrderByCreatedAtDescIdDesc(capKey, "ACTIVE");
        if (skills.isEmpty()) {
            return new CapabilityResolutionResponse(false, capKey, null, null, null, null, null,
                    false, false, List.of(capKey), "No active skill registered for capability: " + capKey);
        }

        List<RuntimeInfo> runtimes = runtimeCatalogClient.fetchRuntimes(bearerToken);
        CapabilitySkillEntity bestSkill = skills.get(0);
        RuntimeInfo matched = null;

        for (CapabilitySkillEntity skill : skills) {
            String desiredType = !isBlank(req.preferredRuntimeType())
                    ? req.preferredRuntimeType().trim().toUpperCase(Locale.ROOT)
                    : skill.getPreferredRuntimeType();
            matched = matchRuntime(runtimes, skill.getRequiredRuntimeCapability(), desiredType, req.requireVerifiedIsolation());
            if (matched != null) {
                bestSkill = skill;
                break;
            }
        }

        boolean requiresHitl = "HIGH".equals(bestSkill.getRiskLevel()) || "CRITICAL".equals(bestSkill.getRiskLevel());
        if (matched == null) {
            return new CapabilityResolutionResponse(
                    false, capKey, bestSkill.getSkillKey(), bestSkill.getToolKey(),
                    null, null, "UNAVAILABLE", false, requiresHitl,
                    List.of(capKey, bestSkill.getSkillKey(), bestSkill.getToolKey()),
                    "No compatible runtime currently available for capability " + bestSkill.getRequiredRuntimeCapability()
            );
        }

        if (!matched.enabled() || !"AVAILABLE".equalsIgnoreCase(matched.status())) {
            return new CapabilityResolutionResponse(
                    false, capKey, bestSkill.getSkillKey(), bestSkill.getToolKey(),
                    matched.runtimeId(), matched.runtimeType(), matched.status(), matched.isolationVerified(),
                    requiresHitl,
                    List.of(capKey, bestSkill.getSkillKey(), bestSkill.getToolKey(), matched.runtimeId()),
                    "Matched runtime " + matched.runtimeId() + " is not enabled (status=" + matched.status() + ")"
            );
        }

        return new CapabilityResolutionResponse(
                true, capKey, bestSkill.getSkillKey(), bestSkill.getToolKey(),
                matched.runtimeId(), matched.runtimeType(), matched.status(), matched.isolationVerified(),
                requiresHitl,
                List.of(capKey, bestSkill.getSkillKey(), bestSkill.getToolKey(), matched.runtimeId()),
                null
        );
    }

    @Transactional(readOnly = true)
    public List<CompatibilityEntry> getCompatibilityMatrix(String bearerToken) {
        List<CapabilitySkillEntity> skills = skillRepository.findByStatusOrderByCapabilityKeyAscSkillKeyAsc("ACTIVE");
        List<RuntimeInfo> runtimes = runtimeCatalogClient.fetchRuntimes(bearerToken);
        List<CompatibilityEntry> out = new ArrayList<>();
        for (CapabilitySkillEntity skill : skills) {
            RuntimeInfo matched = matchRuntime(runtimes, skill.getRequiredRuntimeCapability(), skill.getPreferredRuntimeType(), false);
            out.add(new CompatibilityEntry(
                    skill.getCapabilityKey(),
                    skill.getSkillKey(),
                    skill.getToolKey(),
                    skill.getRequiredRuntimeCapability(),
                    matched != null ? matched.runtimeId() : null,
                    matched != null ? matched.runtimeType() : null,
                    matched != null ? matched.status() : "NONE",
                    matched != null && matched.enabled() && "AVAILABLE".equalsIgnoreCase(matched.status()),
                    skill.getRiskLevel()
            ));
        }
        return out;
    }

    private static RuntimeInfo matchRuntime(
            List<RuntimeInfo> runtimes, String requiredCap, String preferredType, boolean requireVerified
    ) {
        if (runtimes == null || runtimes.isEmpty()) {
            return null;
        }
        RuntimeInfo fallback = null;
        for (RuntimeInfo rt : runtimes) {
            if (rt.capabilities() == null || !rt.capabilities().contains(requiredCap)) {
                continue;
            }
            if (requireVerified && !rt.isolationVerified()) {
                continue;
            }
            if (preferredType != null && preferredType.equalsIgnoreCase(rt.runtimeType())) {
                return rt;
            }
            if (fallback == null) {
                fallback = rt;
            }
        }
        return fallback;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
