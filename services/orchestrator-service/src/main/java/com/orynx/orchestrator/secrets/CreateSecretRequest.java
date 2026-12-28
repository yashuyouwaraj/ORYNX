package com.orynx.orchestrator.secrets;

import jakarta.validation.constraints.NotBlank;
import lombok.*;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CreateSecretRequest {

    @NotBlank
    private String secretKey;

    @NotBlank
    private String value;

    /** Optional UTC expiration instant; must be in the future when supplied. */
    private Instant expiresAt;

    /** Optional organization ID for explicitly authorized organization-scoped metadata sharing. */
    private Long orgId;
}
