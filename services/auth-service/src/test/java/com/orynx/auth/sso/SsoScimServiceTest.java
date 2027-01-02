package com.orynx.auth.sso;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SsoScimServiceTest {

    @Test
    void oidcEnforcesHttpsAndAllowedDomains() {
        OidcSsoService svc = new OidcSsoService();
        assertThrows(IllegalArgumentException.class, () -> svc.registerProvider(
                new OidcSsoService.OidcProviderConfig("acme", "http://insecure.idp", "c1", Set.of("acme.com"), "USER", true)));
        svc.registerProvider(new OidcSsoService.OidcProviderConfig(
                "acme", "https://idp.acme.com", "c1", Set.of("acme.com"), "USER", true));
        assertTrue(svc.isEmailAllowedForOrg("acme", "alice@acme.com"));
        assertFalse(svc.isEmailAllowedForOrg("acme", "eve@evil.com"));
    }

    @Test
    void scimValidatesTokensMapsGroupsAndRevokesUsers() {
        ScimProvisioningService svc = new ScimProvisioningService();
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
    }
}
