package com.orynx.auth.sso;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/v1/auth/scim/v2")
@RequiredArgsConstructor
public class SsoScimController {

    private final ScimProvisioningService scimService;

    @GetMapping("/Users")
    public ResponseEntity<List<ScimProvisioningService.ScimUser>> listUsers(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.ok(scimService.listUsers(orgKey));
    }

    @PostMapping("/Users")
    public ResponseEntity<ScimProvisioningService.ScimUser> createUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @RequestBody Map<String, String> body
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scimService.provisionUser(orgKey, body.get("userName"), body.get("groupExternalId")));
    }

    @PostMapping("/Groups")
    public ResponseEntity<ScimProvisioningService.ScimGroup> upsertGroup(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @RequestBody Map<String, String> body
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scimService.upsertGroup(
                        orgKey, body.get("externalId"), body.get("displayName"), body.get("mappedRole")));
    }

    @DeleteMapping("/Users/{userId}")
    public ResponseEntity<ScimProvisioningService.ScimUser> deactivateUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable String userId
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.ok(scimService.deactivateUser(orgKey, userId));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(SecurityException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("status", 401, "error", "Unauthorized", "message", ex.getMessage()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoSuchElementException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("status", 404, "error", "Not Found", "message", ex.getMessage()));
    }
}
