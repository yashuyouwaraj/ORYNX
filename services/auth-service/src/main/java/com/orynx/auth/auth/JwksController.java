package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Step 39: Publishes RS256 public verification keys as a standard RFC 7517 JWKS document.
 * Never exposes private key parameters.
 */
@RestController
@RequiredArgsConstructor
public class JwksController {

    private final AuthSigningKeyManager signingKeyManager;
    private final AuthSecurityProperties securityProperties;

    @GetMapping(value = "/.well-known/jwks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> jwks() {
        long maxAge = Math.max(0L, securityProperties.getJwt().getJwksCacheMaxAgeSeconds());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(maxAge, TimeUnit.SECONDS).cachePublic())
                .body(signingKeyManager.buildJwksDocument());
    }
}
