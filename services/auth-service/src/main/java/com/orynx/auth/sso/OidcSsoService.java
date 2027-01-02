package com.orynx.auth.sso;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.*;

/**
 * Durable PostgreSQL-backed per-organization OIDC SSO configuration & domain validation.
 * Does not replace or weaken existing JWT/RBAC login.
 */
@Service
@RequiredArgsConstructor
public class OidcSsoService {

    public record OidcProviderConfig(
            String orgKey,
            String issuerUri,
            String clientId,
            Set<String> allowedDomains,
            String defaultRole,
            boolean enabled
    ) {}

    private final SsoOidcProviderRepository providerRepository;

    @Transactional
    public OidcProviderConfig registerProvider(OidcProviderConfig cfg) {
        if (cfg == null || isBlank(cfg.orgKey()) || isBlank(cfg.issuerUri()) || isBlank(cfg.clientId())) {
            throw new IllegalArgumentException("orgKey, issuerUri, and clientId are required");
        }
        URI uri = URI.create(cfg.issuerUri().trim());
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("OIDC issuerUri must use HTTPS");
        }
        String normOrg = cfg.orgKey().trim().toLowerCase(Locale.ROOT);
        String domainsCsv = cfg.allowedDomains() != null
                ? String.join(",", cfg.allowedDomains().stream()
                    .filter(Objects::nonNull)
                    .map(d -> d.trim().toLowerCase(Locale.ROOT))
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .toList())
                : "";
        long now = System.currentTimeMillis();
        SsoOidcProviderEntity entity = providerRepository.findByOrgKey(normOrg)
                .orElseGet(() -> SsoOidcProviderEntity.builder().orgKey(normOrg).createdAt(now).build());
        entity.setIssuerUri(cfg.issuerUri().trim());
        entity.setClientId(cfg.clientId().trim());
        entity.setAllowedDomains(domainsCsv);
        entity.setDefaultRole(!isBlank(cfg.defaultRole()) ? cfg.defaultRole().trim().toUpperCase(Locale.ROOT) : "USER");
        entity.setEnabled(cfg.enabled());
        entity.setUpdatedAt(now);
        providerRepository.save(entity);
        return cfg;
    }

    @Transactional(readOnly = true)
    public boolean isEmailAllowedForOrg(String orgKey, String email) {
        if (isBlank(orgKey) || isBlank(email) || !email.contains("@")) {
            return false;
        }
        Optional<SsoOidcProviderEntity> opt = providerRepository.findByOrgKey(orgKey.trim().toLowerCase(Locale.ROOT));
        if (opt.isEmpty() || !opt.get().isEnabled()) {
            return false;
        }
        String rawDomains = opt.get().getAllowedDomains();
        if (isBlank(rawDomains)) {
            return false;
        }
        String domain = email.substring(email.indexOf('@') + 1).trim().toLowerCase(Locale.ROOT);
        return Arrays.stream(rawDomains.split(","))
                .map(d -> d.trim().toLowerCase(Locale.ROOT))
                .anyMatch(domain::equals);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
