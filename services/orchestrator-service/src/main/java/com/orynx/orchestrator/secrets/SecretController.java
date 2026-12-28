package com.orynx.orchestrator.secrets;

import com.orynx.orchestrator.common.security.UserContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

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
    public List<SecretMetadataResponse> listSecrets(@RequestParam(value = "orgId", required = false) Long orgId) {
        return orgId != null
                ? secretService.listSecrets(UserContext.getUserId(), orgId)
                : secretService.listSecrets(UserContext.getUserId());
    }

    @PostMapping("/{id}/revoke")
    public ResponseEntity<SecretMetadataResponse> revokeSecret(@PathVariable Long id) {
        return ResponseEntity.ok(secretService.revokeSecret(id, UserContext.getUserId()));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteSecret(@PathVariable Long id) {
        secretService.deleteSecret(id, UserContext.getUserId());
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(SecretAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(SecretAccessDeniedException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "status", 403,
                "error", "Forbidden",
                "message", "Access denied for organization scope"
        ));
    }

    @ExceptionHandler(SecretNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(SecretNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                "status", 404,
                "error", "Not Found",
                "message", "Secret not found"
        ));
    }

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        String safeMessage = (ex instanceof IllegalArgumentException && ex.getMessage() != null)
                ? ex.getMessage()
                : "Invalid secret request";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of(
                "status", 400,
                "error", "Bad Request",
                "message", safeMessage
        ));
    }

    @ExceptionHandler(SecretVaultConfigurationException.class)
    public ResponseEntity<Map<String, Object>> handleVaultConfig(SecretVaultConfigurationException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "status", 503,
                "error", "Service Unavailable",
                "message", "Secrets vault is unavailable or not configured"
        ));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleInternalError(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", 500,
                "error", "Internal Server Error",
                "message", "Secret operation failed"
        ));
    }
}
