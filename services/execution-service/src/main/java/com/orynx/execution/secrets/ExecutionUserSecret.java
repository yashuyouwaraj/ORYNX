package com.orynx.execution.secrets;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "user_secrets")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExecutionUserSecret {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "secret_key", nullable = false, length = 64)
    private String secretKey;

    @Column(name = "encrypted_value", nullable = false, columnDefinition = "TEXT")
    private String encryptedValue;

    @Column(name = "iv", nullable = false, length = 64)
    private String iv;

    @Column(name = "key_version", nullable = false)
    private Integer keyVersion;
}
