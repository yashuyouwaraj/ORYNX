package com.orynx.auth.sso;

import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional per-organization OIDC SSO configuration & domain validation.
 * Does not replace or weaken existing JWT/RBAC login.
 */
@Service
public class OidcSsoService {

    public record OidcProviderConfig(
            String orgKey,
            String issuerUri,
            String clientId,
            Set<String> allowedDomains,
            String defaultRole,
            boolean enabled
    ) {}

    private final Map<String, OidcProviderConfig> providers = new ConcurrentHashMap<>();

    public OidcProviderConfig registerProvider(OidcProviderConfig cfg) {
        if (cfg == null || isBlank(cfg.orgKey()) || isBlank(cfg.issuerUri()) || isBlank(cfg.clientId())) {
            throw new IllegalArgumentException("orgKey, issuerUri, and clientId are required");
        }
        URI uri = URI.create(cfg.issuerUri().trim());
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("OIDC issuerUri must use HTTPS");
        }
        providers.put(cfg.orgKey().trim().toLowerCase(Locale.ROOT), cfg);
        return cfg;
    }

    public boolean isEmailAllowedForOrg(String orgKey, String email) {
        if (isBlank(orgKey) || isBlank(email) || !email.contains("@")) {
            return false;
        }
        OidcProviderConfig cfg = providers.get(orgKey.trim().toLowerCase(Locale.ROOT));
        if (cfg == null || !cfg.enabled()) {
            return false;
        }
        if (cfg.allowedDomains() == null || cfg.allowedDomains().isEmpty()) {
            return false;
        }
        String domain = email.substring(email.indexOf('@') + 1).trim().toLowerCase(Locale.ROOT);
        return cfg.allowedDomains().stream()
                .map(d -> d.trim().toLowerCase(Locale.ROOT))
                .anyMatch(domain::equals);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
