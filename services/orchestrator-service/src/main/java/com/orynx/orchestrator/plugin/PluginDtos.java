package com.orynx.orchestrator.plugin;

import java.util.List;

public final class PluginDtos {

    private PluginDtos() {}

    public record RegisterPluginRequest(
            String pluginKey,
            String version,
            String orgKey,
            String displayName,
            String description,
            String visibility,
            String trustTier,
            String requiredRuntimeType,
            List<String> permissions,
            List<String> capabilities,
            String manifestJson
    ) {}

    public record InstallPluginRequest(
            String version,
            String orgKey,
            String configJson
    ) {}

    public record PluginResponse(
            String pluginKey,
            String version,
            Long orgRefId,
            String displayName,
            String description,
            String visibility,
            String trustTier,
            String requiredRuntimeType,
            List<String> permissions,
            List<String> capabilities,
            String manifestSha256,
            String status,
            String installationStatus,
            boolean externalActionsAuthorized,
            Long createdAt,
            Long updatedAt
    ) {}

    public record PluginAuditResponse(
            String eventId,
            String pluginKey,
            String pluginVersion,
            Long userId,
            Long orgRefId,
            String action,
            String outcome,
            String detail,
            Long createdAt
    ) {}
}
