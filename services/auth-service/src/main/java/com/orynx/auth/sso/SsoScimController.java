package com.orynx.auth.sso;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth/scim/v2")
@RequiredArgsConstructor
public class SsoScimController {

    private final ScimProvisioningService scimService;

    @PostMapping("/Users")
    public ResponseEntity<ScimProvisioningService.ScimUser> createUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @RequestBody Map<String, String> body
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scimService.provisionUser(orgKey, body.get("userName"), body.get("groupExternalId")));
    }

    @DeleteMapping("/Users/{userId}")
    public ResponseEntity<ScimProvisioningService.ScimUser> deactivateUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable String userId
    ) {
        String orgKey = scimService.authenticateToken(authHeader);
        return ResponseEntity.ok(scimService.deactivateUser(orgKey, userId));
    }
}
