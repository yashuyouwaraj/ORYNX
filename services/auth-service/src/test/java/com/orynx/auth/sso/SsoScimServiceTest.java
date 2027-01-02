package com.orynx.auth.sso;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SsoScimServiceTest {

    @Test
    void oidcPersistsEnforcesHttpsAndAllowedDomains() {
        SsoOidcProviderRepository repo = mock(SsoOidcProviderRepository.class);
        Map<String, SsoOidcProviderEntity> db = new HashMap<>();
        when(repo.findByOrgKey(anyString())).thenAnswer(inv -> Optional.ofNullable(db.get(inv.getArgument(0))));
        when(repo.save(any(SsoOidcProviderEntity.class))).thenAnswer(inv -> {
            SsoOidcProviderEntity e = inv.getArgument(0);
            db.put(e.getOrgKey(), e);
            return e;
        });

        OidcSsoService svc = new OidcSsoService(repo);
        assertThrows(IllegalArgumentException.class, () -> svc.registerProvider(
                new OidcSsoService.OidcProviderConfig("acme", "http://insecure.idp", "c1", Set.of("acme.com"), "USER", true)));
        svc.registerProvider(new OidcSsoService.OidcProviderConfig(
                "acme", "https://idp.acme.com", "c1", Set.of("acme.com"), "USER", true));
        assertTrue(svc.isEmailAllowedForOrg("acme", "alice@acme.com"));
        assertFalse(svc.isEmailAllowedForOrg("acme", "eve@evil.com"));
    }

    @Test
    void scimPersistsHashedTokensMapsGroupsAuditsAndRevokes() {
        ScimTokenRepository tokenRepo = mock(ScimTokenRepository.class);
        ScimGroupRepository groupRepo = mock(ScimGroupRepository.class);
        ScimUserRepository userRepo = mock(ScimUserRepository.class);
        ScimAuditEventRepository auditRepo = mock(ScimAuditEventRepository.class);

        Map<String, ScimTokenEntity> tokens = new HashMap<>();
        Map<String, ScimGroupEntity> groups = new HashMap<>();
        Map<String, ScimUserEntity> users = new HashMap<>();
        List<ScimAuditEventEntity> audits = new ArrayList<>();

        when(tokenRepo.save(any())).thenAnswer(inv -> {
            ScimTokenEntity t = inv.getArgument(0);
            tokens.put(t.getTokenHash(), t);
            return t;
        });
        when(tokenRepo.findByTokenHash(anyString())).thenAnswer(inv -> Optional.ofNullable(tokens.get(inv.getArgument(0))));
        when(tokenRepo.findByTokenHashAndActiveTrue(anyString())).thenAnswer(inv ->
                Optional.ofNullable(tokens.get(inv.getArgument(0))).filter(ScimTokenEntity::isActive));

        when(groupRepo.save(any())).thenAnswer(inv -> {
            ScimGroupEntity g = inv.getArgument(0);
            groups.put(g.getOrgKey() + ":" + g.getExternalId(), g);
            return g;
        });
        when(groupRepo.findByOrgKeyAndExternalId(anyString(), anyString())).thenAnswer(inv ->
                Optional.ofNullable(groups.get(inv.getArgument(0) + ":" + inv.getArgument(1))));

        when(userRepo.save(any())).thenAnswer(inv -> {
            ScimUserEntity u = inv.getArgument(0);
            users.put(u.getScimUserId(), u);
            return u;
        });
        when(userRepo.findByScimUserId(anyString())).thenAnswer(inv -> Optional.ofNullable(users.get(inv.getArgument(0))));
        when(userRepo.findByOrgKeyAndUserName(anyString(), anyString())).thenAnswer(inv ->
                users.values().stream()
                        .filter(u -> u.getOrgKey().equals(inv.getArgument(0)) && u.getUserName().equals(inv.getArgument(1)))
                        .findFirst());
        when(auditRepo.save(any())).thenAnswer(inv -> {
            ScimAuditEventEntity a = inv.getArgument(0);
            audits.add(a);
            return a;
        });

        ScimProvisioningService svc = new ScimProvisioningService(tokenRepo, groupRepo, userRepo, auditRepo);
        String hash = svc.registerScimToken("acme", "scim-secret-token");
        assertNotEquals("scim-secret-token", hash);
        assertEquals("acme", svc.authenticateToken("Bearer scim-secret-token"));
        assertThrows(SecurityException.class, () -> svc.authenticateToken("Bearer wrong"));

        svc.upsertGroup("acme", "grp-admins", "Admins", "ADMIN");
        var user = svc.provisionUser("acme", "alice@acme.com", "grp-admins");
        assertEquals("ADMIN", user.role());
        assertTrue(user.active());

        var revoked = svc.deactivateUser("acme", user.id());
        assertFalse(revoked.active());

        svc.revokeToken("scim-secret-token");
        assertThrows(SecurityException.class, () -> svc.authenticateToken("Bearer scim-secret-token"));
        assertTrue(audits.size() >= 4);
    }
}
