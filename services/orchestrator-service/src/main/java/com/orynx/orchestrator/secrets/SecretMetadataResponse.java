package com.orynx.orchestrator.secrets;

import lombok.*;

import java.time.Instant;

/**
 * Metadata-only secret representation. Never contains plaintext or ciphertext secret values.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SecretMetadataResponse {

    private Long id;
    private Long orgId;
    private String secretKey;
    private Integer keyVersion;
    private Instant expiresAt;
    private Instant revokedAt;
    private Instant lastUsedAt;
    private boolean active;
    private Instant createdAt;
    private Instant updatedAt;
}
