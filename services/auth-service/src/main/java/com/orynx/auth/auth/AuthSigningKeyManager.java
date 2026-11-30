package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityMetrics;
import com.orynx.auth.security.AuthSecurityProperties;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Step 39: Manages RS256 signing keypairs, multi-key verification ring, JWKS publication,
 * key rotation, and emergency key retirement for auth-service.
 *
 * <p>Private key material is never logged, never exposed in JWKS, and never distributed
 * to downstream services.
 */
@Slf4j
public class AuthSigningKeyManager {

    public static final int MIN_RSA_KEY_BITS = 2048;

    public record ActiveSigningKey(String kid, RSAPrivateKey privateKey, RSAPublicKey publicKey) {}

    private final AtomicReference<ActiveSigningKey> activeKey = new AtomicReference<>();
    private final ConcurrentHashMap<String, RSAPublicKey> verificationKeys = new ConcurrentHashMap<>();
    private final AuthSecurityMetrics metrics;

    public AuthSigningKeyManager(AuthSecurityProperties securityProperties, AuthSecurityMetrics metrics) {
        this(securityProperties, metrics, false);
    }

    public AuthSigningKeyManager(
            AuthSecurityProperties securityProperties,
            AuthSecurityMetrics metrics,
            boolean productionProfileActive
    ) {
        this.metrics = metrics;
        initialize(securityProperties != null ? securityProperties.getJwt() : new AuthSecurityProperties.Jwt(), productionProfileActive);
    }

    /**
     * Convenience constructor for unit tests with an explicit pre-generated RSA keypair.
     */
    public AuthSigningKeyManager(String kid, RSAPrivateKey privateKey, RSAPublicKey publicKey) {
        this.metrics = null;
        setActiveKeyInternal(kid, privateKey, publicKey);
    }

    private void initialize(AuthSecurityProperties.Jwt jwtCfg, boolean productionProfileActive) {
        String configuredKid = (jwtCfg.getActiveKeyId() != null && !jwtCfg.getActiveKeyId().isBlank())
                ? jwtCfg.getActiveKeyId().trim()
                : "orynx-key-1";

        String privPem = resolvePem(jwtCfg.getPrivateKeyPem(), jwtCfg.getPrivateKeyPath(), "private");
        String pubPem = resolvePem(jwtCfg.getPublicKeyPem(), jwtCfg.getPublicKeyPath(), "public");

        if (privPem != null && !privPem.isBlank()) {
            RSAPrivateKey privKey = parseRsaPrivateKey(privPem);
            RSAPublicKey pubKey = (pubPem != null && !pubPem.isBlank())
                    ? parseRsaPublicKey(pubPem)
                    : derivePublicKey(privKey);
            verifyKeyPairMatch(privKey, pubKey);
            setActiveKeyInternal(configuredKid, privKey, pubKey);
            log.info("Initialized RS256 signing key (kid={}, bits={})", configuredKid, pubKey.getModulus().bitLength());
        } else if (jwtCfg.isEphemeralDevKeyEnabled()) {
            if (productionProfileActive) {
                throw new IllegalStateException(
                        "Ephemeral dev RS256 key generation is prohibited when production profile is active"
                );
            }
            KeyPair kp = generateRsaKeyPair();
            setActiveKeyInternal(configuredKid, (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
            log.warn("Initialized ephemeral dev-only RS256 signing key (kid={}, bits={}); do NOT use in production",
                    configuredKid, ((RSAPublicKey) kp.getPublic()).getModulus().bitLength());
        } else {
            throw new IllegalStateException(
                    "RS256 private signing key is required (configure orynx.auth.jwt.private-key-pem or private-key-path, " +
                    "or explicitly enable orynx.auth.jwt.ephemeral-dev-key-enabled=true for local development)"
            );
        }

        if (jwtCfg.getAdditionalPublicKeys() != null) {
            for (Map.Entry<String, String> entry : jwtCfg.getAdditionalPublicKeys().entrySet()) {
                String extraKid = entry.getKey() != null ? entry.getKey().trim() : "";
                String extraPem = entry.getValue();
                if (!extraKid.isBlank() && extraPem != null && !extraPem.isBlank()) {
                    RSAPublicKey extraPub = parseRsaPublicKey(extraPem);
                    verificationKeys.putIfAbsent(extraKid, extraPub);
                    log.info("Loaded additional verification public key for rotation overlap (kid={}, bits={})",
                            extraKid, extraPub.getModulus().bitLength());
                }
            }
        }
    }

    private void setActiveKeyInternal(String kid, RSAPrivateKey privateKey, RSAPublicKey publicKey) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalStateException("Active signing key id (kid) must not be blank");
        }
        validateRsaPublicKey(publicKey, kid);
        String trimmedKid = kid.trim();
        activeKey.set(new ActiveSigningKey(trimmedKid, privateKey, publicKey));
        verificationKeys.put(trimmedKid, publicKey);
    }

    public ActiveSigningKey getActiveSigningKey() {
        ActiveSigningKey current = activeKey.get();
        if (current == null) {
            throw new IllegalStateException("No active RS256 signing key available");
        }
        return current;
    }

    public RSAPublicKey getVerificationKey(String kid) {
        if (kid == null || kid.isBlank()) {
            return null;
        }
        return verificationKeys.get(kid.trim());
    }

    public Map<String, RSAPublicKey> getAllVerificationKeys() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(verificationKeys));
    }

    /**
     * Rotates the active signing key to a newly generated RSA-2048 keypair, preserving
     * previous public keys in the JWKS verification ring for overlap verification.
     */
    public synchronized String rotateSigningKey(String requestedKid) {
        String newKid = (requestedKid != null && !requestedKid.isBlank())
                ? requestedKid.trim()
                : "orynx-key-" + UUID.randomUUID().toString().substring(0, 8);
        if (verificationKeys.containsKey(newKid)) {
            throw new IllegalArgumentException("Key id already exists in verification ring: " + newKid);
        }
        KeyPair kp = generateRsaKeyPair();
        setActiveKeyInternal(newKid, (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
        if (metrics != null) {
            metrics.recordKeyRotation("rotated");
        }
        log.info("Rotated active RS256 signing key to kid={} (verificationKeysCount={})", newKid, verificationKeys.size());
        return newKid;
    }

    /**
     * Retires a verification key from the JWKS ring. If {@code emergency} is true and {@code kid}
     * is currently active, immediately rotates to a fresh key before removing the compromised key.
     */
    public synchronized String retireVerificationKey(String kid, boolean emergency) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("Key id (kid) must not be blank");
        }
        String trimmedKid = kid.trim();
        ActiveSigningKey current = activeKey.get();
        String replacementKid = null;
        if (current != null && current.kid().equals(trimmedKid)) {
            if (!emergency) {
                throw new IllegalArgumentException("Cannot retire the active signing key without emergency=true or rotating first");
            }
            replacementKid = rotateSigningKey(null);
        }
        RSAPublicKey removed = verificationKeys.remove(trimmedKid);
        if (removed == null) {
            throw new IllegalArgumentException("Unknown key id (kid): " + trimmedKid);
        }
        if (metrics != null) {
            metrics.recordKeyRotation(emergency ? "emergency_retired" : "retired");
        }
        log.warn("Retired RS256 verification key kid={} (emergency={}, replacementKid={})",
                trimmedKid, emergency, replacementKid);
        return replacementKid;
    }

    /**
     * Builds an RFC 7517 compliant JWKS document containing ONLY public RSA key parameters.
     */
    public Map<String, Object> buildJwksDocument() {
        List<Map<String, Object>> keys = new ArrayList<>();
        for (Map.Entry<String, RSAPublicKey> entry : verificationKeys.entrySet()) {
            RSAPublicKey pub = entry.getValue();
            Map<String, Object> jwk = new LinkedHashMap<>();
            jwk.put("kty", "RSA");
            jwk.put("use", "sig");
            jwk.put("alg", "RS256");
            jwk.put("kid", entry.getKey());
            jwk.put("n", base64UrlUnsigned(pub.getModulus()));
            jwk.put("e", base64UrlUnsigned(pub.getPublicExponent()));
            keys.add(jwk);
        }
        return Map.of("keys", keys);
    }

    public Map<String, Object> getKeyMetadata() {
        ActiveSigningKey current = activeKey.get();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("activeKid", current != null ? current.kid() : null);
        meta.put("algorithm", "RS256");
        meta.put("verificationKids", new ArrayList<>(verificationKeys.keySet()));
        return meta;
    }

    public static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(MIN_RSA_KEY_BITS);
            return kpg.generateKeyPair();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("RSA KeyPairGenerator unavailable", ex);
        }
    }

    private static String resolvePem(String inlinePem, String filePath, String label) {
        if (inlinePem != null && !inlinePem.isBlank()) {
            return inlinePem.replace("\\n", "\n").trim();
        }
        if (filePath != null && !filePath.isBlank()) {
            try {
                return Files.readString(Path.of(filePath.trim()), StandardCharsets.UTF_8).trim();
            } catch (IOException ex) {
                throw new IllegalStateException("Failed to read RS256 " + label + " key from path", ex);
            }
        }
        return null;
    }

    private static RSAPrivateKey parseRsaPrivateKey(String pem) {
        try {
            String normalized = stripPemHeaders(pem, "PRIVATE KEY");
            byte[] der = Base64.getDecoder().decode(normalized);
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            PrivateKey pk = KeyFactory.getInstance("RSA").generatePrivate(spec);
            if (!(pk instanceof RSAPrivateKey rsaPriv)) {
                throw new IllegalStateException("Configured private key is not an RSA private key");
            }
            if (rsaPriv.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
                throw new IllegalStateException("RSA private key must be at least " + MIN_RSA_KEY_BITS + " bits");
            }
            return rsaPriv;
        } catch (IllegalArgumentException | InvalidKeySpecException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Invalid PKCS#8 RSA private key configuration", ex);
        }
    }

    public static RSAPublicKey parseRsaPublicKey(String pem) {
        try {
            String normalized = stripPemHeaders(pem.replace("\\n", "\n"), "PUBLIC KEY");
            byte[] der = Base64.getDecoder().decode(normalized);
            X509EncodedKeySpec spec = new X509EncodedKeySpec(der);
            PublicKey pk = KeyFactory.getInstance("RSA").generatePublic(spec);
            if (!(pk instanceof RSAPublicKey rsaPub)) {
                throw new IllegalStateException("Configured public key is not an RSA public key");
            }
            validateRsaPublicKey(rsaPub, "configured");
            return rsaPub;
        } catch (IllegalArgumentException | InvalidKeySpecException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Invalid X.509 RSA public key configuration", ex);
        }
    }

    private static RSAPublicKey derivePublicKey(RSAPrivateKey privKey) {
        if (!(privKey instanceof RSAPrivateCrtKey crtKey)) {
            throw new IllegalStateException("Cannot derive RSA public key from non-CRT private key; provide public-key-pem");
        }
        try {
            RSAPublicKeySpec pubSpec = new RSAPublicKeySpec(crtKey.getModulus(), crtKey.getPublicExponent());
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(pubSpec);
        } catch (InvalidKeySpecException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to derive RSA public key from CRT private key", ex);
        }
    }

    private static void verifyKeyPairMatch(RSAPrivateKey privKey, RSAPublicKey pubKey) {
        if (!privKey.getModulus().equals(pubKey.getModulus())) {
            throw new IllegalStateException("Configured RS256 public key does not match private key modulus");
        }
    }

    private static void validateRsaPublicKey(RSAPublicKey pubKey, String kid) {
        if (pubKey == null || pubKey.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
            throw new IllegalStateException("RSA public key for kid=" + kid + " must be at least " + MIN_RSA_KEY_BITS + " bits");
        }
    }

    private static String stripPemHeaders(String pem, String expectedType) {
        return pem
                .replace("-----BEGIN " + expectedType + "-----", "")
                .replace("-----END " + expectedType + "-----", "")
                .replaceAll("\\s+", "");
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] stripped = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, stripped, 0, stripped.length);
            bytes = stripped;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
