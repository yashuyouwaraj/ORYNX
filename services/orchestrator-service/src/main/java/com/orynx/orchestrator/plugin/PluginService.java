package com.orynx.orchestrator.plugin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.capability.CapabilityConflictException;
import com.orynx.orchestrator.capability.CapabilityValidationException;
import com.orynx.orchestrator.capability.RuntimeCatalogClient;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import com.orynx.orchestrator.plugin.PluginDtos.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@Slf4j
public class PluginService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PluginRepository pluginRepository;
    private final PluginInstallationRepository installationRepository;
    private final PluginAuditEventRepository auditRepository;
    private final RuntimeCatalogClient runtimeCatalogClient;
    private final EnterpriseService enterpriseService;

    @Autowired
    public PluginService(
            PluginRepository pluginRepository,
            PluginInstallationRepository installationRepository,
            PluginAuditEventRepository auditRepository,
            RuntimeCatalogClient runtimeCatalogClient,
            @Autowired(required = false) EnterpriseService enterpriseService
    ) {
        this.pluginRepository = pluginRepository;
        this.installationRepository = installationRepository;
        this.auditRepository = auditRepository;
        this.runtimeCatalogClient = runtimeCatalogClient;
        this.enterpriseService = enterpriseService;
    }

    @Transactional
    public PluginResponse registerPlugin(Long userId, RegisterPluginRequest req) {
        requireUser(userId);
        if (req == null) {
            throw new CapabilityValidationException("RegisterPluginRequest is required");
        }
        String key = PluginManifestValidator.validateKey(req.pluginKey());
        String version = PluginManifestValidator.validateVersion(req.version());
        if (req.displayName() == null || req.displayName().isBlank()) {
            throw new CapabilityValidationException("displayName is required");
        }
        String visibility = req.visibility() != null && !req.visibility().isBlank()
                ? req.visibility().trim().toUpperCase(Locale.ROOT)
                : "ORG_PRIVATE";
        if (!PluginManifestValidator.ALLOWED_VISIBILITY.contains(visibility)) {
            throw new CapabilityValidationException("Invalid visibility: " + visibility);
        }
        String trustTier = req.trustTier() != null && !req.trustTier().isBlank()
                ? req.trustTier().trim().toUpperCase(Locale.ROOT)
                : ("ORG_PRIVATE".equals(visibility) ? "ORG_PRIVATE" : "UNTRUSTED");
        if (!PluginManifestValidator.ALLOWED_TRUST_TIERS.contains(trustTier)) {
            throw new CapabilityValidationException("Invalid trustTier: " + trustTier);
        }
        List<String> perms = PluginManifestValidator.validatePermissions(req.permissions(), trustTier);
        String rtType = PluginManifestValidator.validateRuntimeType(req.requiredRuntimeType());
        List<String> caps = req.capabilities() != null
                ? req.capabilities().stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList()
                : List.of();
        if (caps.isEmpty()) {
            throw new CapabilityValidationException("At least one capability must be declared");
        }
        if (pluginRepository.existsByPluginKeyAndVersion(key, version)) {
            throw new CapabilityConflictException("Plugin '" + key + "' version '" + version + "' already exists");
        }

        Long orgRefId = null;
        if ("ORG_PRIVATE".equals(visibility) && enterpriseService != null) {
            orgRefId = enterpriseService.resolveOrgForCreate(userId, req.orgKey());
        }

        String manifestJson = req.manifestJson() != null && !req.manifestJson().isBlank()
                ? req.manifestJson().trim()
                : toJson(Map.of("pluginKey", key, "version", version, "permissions", perms, "capabilities", caps));
        String sha256 = PluginManifestValidator.sha256(manifestJson);
        long now = System.currentTimeMillis();

        PluginEntity entity = pluginRepository.save(PluginEntity.builder()
                .pluginKey(key)
                .version(version)
                .orgRefId(orgRefId)
                .displayName(req.displayName().trim())
                .description(req.description() != null ? req.description().trim() : null)
                .visibility(visibility)
                .trustTier(trustTier)
                .requiredRuntimeType(rtType)
                .permissionsJson(toJson(perms))
                .capabilitiesJson(toJson(caps))
                .manifestJson(manifestJson)
                .manifestSha256(sha256)
                .status("ACTIVE")
                .createdByUserId(userId)
                .createdAt(now)
                .updatedAt(now)
                .build());

        audit(key, version, userId, orgRefId, "REGISTER", "SUCCESS", "trust=" + trustTier + ", visibility=" + visibility);
        return toResponse(entity, null);
    }

    @Transactional(readOnly = true)
    public List<PluginResponse> listCatalog(Long userId, String orgKey) {
        requireUser(userId);
        Long targetOrgRefId = resolveOptionalOrg(userId, orgKey);
        Set<Long> allowedOrgs = resolveAllowedOrgs(userId, orgKey);
        List<PluginEntity> all = pluginRepository.findAllByOrderByPluginKeyAscCreatedAtDesc();
        List<PluginResponse> out = new ArrayList<>();
        for (PluginEntity p : all) {
            if ("ORG_PRIVATE".equals(p.getVisibility())) {
                if (p.getOrgRefId() != null && !allowedOrgs.contains(p.getOrgRefId())
                        && !Objects.equals(p.getCreatedByUserId(), userId)) {
                    continue;
                }
            }
            PluginInstallationEntity inst = installationRepository
                    .findByPluginKeyAndUserIdAndOrgRefId(p.getPluginKey(), userId, targetOrgRefId)
                    .orElse(null);
            out.add(toResponse(p, inst));
        }
        return out;
    }

    @Transactional
    public PluginResponse installPlugin(Long userId, String rawKey, InstallPluginRequest req, String bearerToken) {
        requireUser(userId);
        String key = PluginManifestValidator.validateKey(rawKey);
        Long orgRefId = resolveOptionalOrg(userId, req != null ? req.orgKey() : null);

        PluginEntity plugin = resolvePluginVersion(key, req != null ? req.version() : null);
        verifyVisibilityAccess(userId, plugin);

        if (plugin.getRequiredRuntimeType() != null) {
            List<RuntimeCatalogClient.RuntimeInfo> runtimes = runtimeCatalogClient.fetchRuntimes(bearerToken);
            boolean compatible = runtimes.stream()
                    .anyMatch(r -> plugin.getRequiredRuntimeType().equalsIgnoreCase(r.runtimeType()));
            if (!runtimes.isEmpty() && !compatible) {
                audit(key, plugin.getVersion(), userId, orgRefId, "INSTALL", "DENIED",
                        "Incompatible runtime: " + plugin.getRequiredRuntimeType());
                throw new CapabilityValidationException(
                        "Required runtime not registered: " + plugin.getRequiredRuntimeType());
            }
        }

        long now = System.currentTimeMillis();
        PluginInstallationEntity inst = installationRepository
                .findByPluginKeyAndUserIdAndOrgRefId(key, userId, orgRefId)
                .map(existing -> {
                    existing.setPluginId(plugin.getId());
                    existing.setPluginVersion(plugin.getVersion());
                    existing.setStatus("INSTALLED");
                    // Installation never silently authorizes external actions
                    existing.setExternalActionsAuthorized(false);
                    existing.setConfigJson(req != null ? req.configJson() : existing.getConfigJson());
                    existing.setUpdatedAt(now);
                    return existing;
                })
                .orElseGet(() -> PluginInstallationEntity.builder()
                        .pluginId(plugin.getId())
                        .pluginKey(key)
                        .pluginVersion(plugin.getVersion())
                        .userId(userId)
                        .orgRefId(orgRefId)
                        .status("INSTALLED")
                        .externalActionsAuthorized(false)
                        .configJson(req != null ? req.configJson() : null)
                        .installedAt(now)
                        .updatedAt(now)
                        .build());

        inst = installationRepository.save(inst);
        audit(key, plugin.getVersion(), userId, orgRefId, "INSTALL", "SUCCESS",
                "Installed with externalActionsAuthorized=false");
        return toResponse(plugin, inst);
    }

    @Transactional
    public PluginResponse setInstallationStatus(Long userId, String rawKey, String orgKey, String newStatus) {
        requireUser(userId);
        String key = PluginManifestValidator.validateKey(rawKey);
        Long orgRefId = resolveOptionalOrg(userId, orgKey);
        PluginInstallationEntity inst = installationRepository
                .findByPluginKeyAndUserIdAndOrgRefId(key, userId, orgRefId)
                .orElseThrow(() -> new NoSuchElementException("Plugin is not installed: " + key));
        PluginEntity plugin = pluginRepository.findById(inst.getPluginId())
                .orElseThrow(() -> new NoSuchElementException("Plugin record missing: " + key));
        verifyVisibilityAccess(userId, plugin);
        inst.setStatus(newStatus);
        inst.setUpdatedAt(System.currentTimeMillis());
        installationRepository.save(inst);
        audit(key, inst.getPluginVersion(), userId, orgRefId, newStatus, "SUCCESS", "Installation updated");
        return toResponse(plugin, inst);
    }

    /**
     * Authoritative pre-execution governance check for plugin invocations.
     * Blocks inactive/uninstalled/revoked plugins, cross-org access, and unauthorized external actions.
     */
    @Transactional
    public PluginResponse assertPluginExecutable(
            Long userId, String rawKey, String orgKey, boolean requiresExternalAction
    ) {
        requireUser(userId);
        String key = PluginManifestValidator.validateKey(rawKey);
        Long orgRefId = resolveOptionalOrg(userId, orgKey);
        PluginInstallationEntity inst = installationRepository
                .findByPluginKeyAndUserIdAndOrgRefId(key, userId, orgRefId)
                .orElseThrow(() -> new UnauthorizedException("Plugin is not installed: " + key));
        PluginEntity plugin = pluginRepository.findById(inst.getPluginId())
                .orElseThrow(() -> new UnauthorizedException("Plugin record missing: " + key));
        verifyVisibilityAccess(userId, plugin);
        if (!"ACTIVE".equals(plugin.getStatus())) {
            audit(key, plugin.getVersion(), userId, orgRefId, "EXECUTE_CHECK", "DENIED",
                    "Plugin status=" + plugin.getStatus());
            throw new UnauthorizedException("Plugin is not active globally: " + key);
        }
        if (!"ACTIVE".equals(inst.getStatus())) {
            audit(key, inst.getPluginVersion(), userId, orgRefId, "EXECUTE_CHECK", "DENIED",
                    "Installation status=" + inst.getStatus());
            throw new UnauthorizedException("Plugin installation is not ACTIVE: " + key);
        }
        if (requiresExternalAction && !inst.isExternalActionsAuthorized()) {
            audit(key, inst.getPluginVersion(), userId, orgRefId, "EXECUTE_CHECK", "DENIED",
                    "External actions not authorized");
            throw new UnauthorizedException("External actions are not authorized for plugin: " + key);
        }
        audit(key, inst.getPluginVersion(), userId, orgRefId, "EXECUTE_CHECK", "SUCCESS",
                "Authorized (external=" + requiresExternalAction + ")");
        return toResponse(plugin, inst);
    }

    @Transactional(readOnly = true)
    public List<PluginAuditResponse> listAudit(Long userId, String rawKey) {
        requireUser(userId);
        String key = PluginManifestValidator.validateKey(rawKey);
        return auditRepository.findByPluginKeyOrderByCreatedAtDescIdDesc(key).stream()
                .map(e -> new PluginAuditResponse(
                        e.getEventId(), e.getPluginKey(), e.getPluginVersion(), e.getUserId(),
                        e.getOrgRefId(), e.getAction(), e.getOutcome(), e.getDetail(), e.getCreatedAt()
                )).toList();
    }

    private PluginEntity resolvePluginVersion(String key, String version) {
        if (version != null && !version.isBlank()) {
            return pluginRepository.findByPluginKeyAndVersion(key, version.trim())
                    .orElseThrow(() -> new NoSuchElementException("Plugin not found: " + key + "@" + version));
        }
        return pluginRepository.findByPluginKeyOrderByCreatedAtDescIdDesc(key).stream()
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Plugin not found: " + key));
    }

    private void verifyVisibilityAccess(Long userId, PluginEntity plugin) {
        if ("ORG_PRIVATE".equals(plugin.getVisibility()) && plugin.getOrgRefId() != null
                && !Objects.equals(plugin.getCreatedByUserId(), userId)) {
            if (enterpriseService == null) {
                throw new UnauthorizedException("Access denied to organization-private plugin: " + plugin.getPluginKey());
            }
            enterpriseService.verifyOrgAccess(userId, plugin.getOrgRefId(), false);
        }
    }

    private Long resolveOptionalOrg(Long userId, String orgKey) {
        if (enterpriseService == null || orgKey == null || orgKey.isBlank()) {
            return null;
        }
        return enterpriseService.resolveOrgForCreate(userId, orgKey.trim());
    }

    private Set<Long> resolveAllowedOrgs(Long userId, String orgKey) {
        if (enterpriseService == null) {
            return Set.of();
        }
        return enterpriseService.resolveListScope(userId, orgKey).orgRefIds();
    }

    private void audit(String key, String version, Long userId, Long orgRefId, String action, String outcome, String detail) {
        auditRepository.save(PluginAuditEventEntity.builder()
                .eventId("paud-" + UUID.randomUUID().toString().substring(0, 12))
                .pluginKey(key)
                .pluginVersion(version)
                .userId(userId)
                .orgRefId(orgRefId)
                .action(action)
                .outcome(outcome)
                .detail(detail)
                .createdAt(System.currentTimeMillis())
                .build());
    }

    private static void requireUser(Long userId) {
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("Valid authenticated user context is required");
        }
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static List<String> fromJsonList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private static PluginResponse toResponse(PluginEntity p, PluginInstallationEntity inst) {
        return new PluginResponse(
                p.getPluginKey(), p.getVersion(), p.getOrgRefId(), p.getDisplayName(),
                p.getDescription(), p.getVisibility(), p.getTrustTier(), p.getRequiredRuntimeType(),
                fromJsonList(p.getPermissionsJson()), fromJsonList(p.getCapabilitiesJson()),
                p.getManifestSha256(), p.getStatus(),
                inst != null ? inst.getStatus() : null,
                inst != null && inst.isExternalActionsAuthorized(),
                p.getCreatedAt(), p.getUpdatedAt()
        );
    }
}
