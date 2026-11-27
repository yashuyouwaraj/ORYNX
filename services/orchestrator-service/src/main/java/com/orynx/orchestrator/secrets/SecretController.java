package com.orynx.orchestrator.secrets;

import com.orynx.orchestrator.common.security.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/secrets")
@RequiredArgsConstructor
public class SecretController {

    private final SecretService secretService;

    @PostMapping
    public ResponseEntity<SecretMetadataResponse> createSecret(@Valid @RequestBody CreateSecretRequest request) {
        SecretMetadataResponse created = secretService.createOrUpdateSecret(request, UserContext.getUserId());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping
    public List<SecretMetadataResponse> listSecrets() {
        return secretService.listSecrets(UserContext.getUserId());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteSecret(@PathVariable Long id) {
        secretService.deleteSecret(id, UserContext.getUserId());
        return ResponseEntity.noContent().build();
    }
}
