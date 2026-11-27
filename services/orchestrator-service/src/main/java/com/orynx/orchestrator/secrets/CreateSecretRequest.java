package com.orynx.orchestrator.secrets;

import jakarta.validation.constraints.NotBlank;
import lombok.*;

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
}
