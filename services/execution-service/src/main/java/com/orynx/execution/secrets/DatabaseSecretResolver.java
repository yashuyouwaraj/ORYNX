package com.orynx.execution.secrets;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Component
@RequiredArgsConstructor
public class DatabaseSecretResolver implements SecretResolver {

    private final ExecutionUserSecretRepository repository;
    private final SecretCipher cipher;

    @Override
    @Transactional(readOnly = true)
    public Optional<String> resolve(Long userId, String secretKey) {
        if (userId == null || secretKey == null || secretKey.isBlank()) {
            return Optional.empty();
        }
        return repository.findByUserIdAndSecretKey(userId, secretKey.trim())
                .map(s -> cipher.decrypt(
                        s.getEncryptedValue(),
                        s.getIv(),
                        s.getKeyVersion() != null ? s.getKeyVersion() : 1
                ));
    }
}
