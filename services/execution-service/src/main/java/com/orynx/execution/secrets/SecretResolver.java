package com.orynx.execution.secrets;

import java.util.Optional;

/**
 * Runtime abstraction for resolving user-owned secrets in execution-service.
 * Keeps HttpCallTaskHandler decoupled from secret storage implementation so future
 * phases can migrate to an internal Secrets RPC or external KMS without handler changes.
 */
public interface SecretResolver {

    Optional<String> resolve(Long userId, String secretKey);
}
