package com.orynx.auth.sso;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SCIM v2 provisioning service with SHA-256 bearer token hashing,
 * group->role mapping, and instant user revocation.
 */
@Service
public class ScimProvisioningService {

    public record ScimUser(String id, String orgKey, String userName, String role, boolean active) {}
    public record ScimGroup(String externalId, String orgKey, String displayName, String mappedRole) {}

    private final Map<String, String> tokenHashToOrg = new ConcurrentHashMap<>();
    private final Map<String, ScimUser> users = new ConcurrentHashMap<>();
    private final Map<String, ScimGroup> groups = new ConcurrentHashMap<>();

    public String registerScimToken(String orgKey, String rawToken) {
        String hash = sha256Hex(rawToken);
        tokenHashToOrg.put(hash, orgKey.trim().toLowerCase(Locale.ROOT));
        return hash;
    }

    public String authenticateToken(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new SecurityException("Missing SCIM bearer token");
        }
        String hash = sha256Hex(authorizationHeader.substring(7).trim());
        String org = tokenHashToOrg.get(hash);
        if (org == null) {
            throw new SecurityException("Invalid or revoked SCIM token");
        }
        return org;
    }

    public void revokeToken(String rawToken) {
        tokenHashToOrg.remove(sha256Hex(rawToken));
    }

    public ScimGroup upsertGroup(String orgKey, String externalId, String displayName, String mappedRole) {
        String role = mappedRole != null ? mappedRole.trim().toUpperCase(Locale.ROOT) : "USER";
        ScimGroup g = new ScimGroup(externalId, orgKey, displayName, role);
        groups.put(orgKey + ":" + externalId, g);
        return g;
    }

    public ScimUser provisionUser(String orgKey, String userName, String groupExternalId) {
        String role = "USER";
        if (groupExternalId != null) {
            ScimGroup g = groups.get(orgKey + ":" + groupExternalId);
            if (g != null) role = g.mappedRole();
        }
        String id = "scim-" + UUID.randomUUID().toString().substring(0, 10);
        ScimUser u = new ScimUser(id, orgKey, userName, role, true);
        users.put(id, u);
        return u;
    }

    public ScimUser deactivateUser(String orgKey, String userId) {
        ScimUser cur = users.get(userId);
        if (cur == null || !Objects.equals(cur.orgKey(), orgKey)) {
            throw new NoSuchElementException("SCIM user not found in organization");
        }
        ScimUser deactivated = new ScimUser(cur.id(), cur.orgKey(), cur.userName(), cur.role(), false);
        users.put(userId, deactivated);
        return deactivated;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
