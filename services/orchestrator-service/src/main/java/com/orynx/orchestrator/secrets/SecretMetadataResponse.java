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
    private String secretKey;
    private Integer keyVersion;
    private Instant createdAt;
    private Instant updatedAt;
}
