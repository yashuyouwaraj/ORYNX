package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityProperties;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.security.SignatureException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JwtServiceTest {

    private static final long ONE_HOUR_MS = 3600000L;

    private static JwtService newRs256Service(long expirationMs) {
        KeyPair kp = AuthSigningKeyManager.generateRsaKeyPair();
        AuthSigningKeyManager km = new AuthSigningKeyManager("test-key-1", (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
        return new JwtService(km, expirationMs, new AuthSecurityProperties());
    }

    @Test
    @DisplayName("Should generate RS256 token and validate successfully")
    void shouldGenerateAndValidateTokenSuccessfully() {
        JwtService jwtService = newRs256Service(ONE_HOUR_MS);
        String email = "engineer@orynx.io";

        String token = jwtService.generateToken(email);

        assertThat(token).isNotBlank();
        assertThat(jwtService.extractEmail(token)).isEqualTo(email);
        assertThat(jwtService.isTokenValid(token, email)).isTrue();
    }

    @Test
    @DisplayName("Should generate token with userId claim and extract userId successfully")
    void shouldGenerateAndExtractUserIdSuccessfully() {
        JwtService jwtService = newRs256Service(ONE_HOUR_MS);
        String email = "alice@orynx.io";
        Long userId = 42L;

        String token = jwtService.generateToken(email, userId);

        assertThat(token).isNotBlank();
        assertThat(jwtService.extractEmail(token)).isEqualTo(email);
        assertThat(jwtService.extractUserId(token)).isEqualTo(42L);
        assertThat(jwtService.isTokenValid(token, email)).isTrue();
    }

    @Test
    @DisplayName("Should return null userId when token does not contain userId claim")
    void shouldReturnNullUserIdWhenTokenHasNoUserIdClaim() {
        JwtService jwtService = newRs256Service(ONE_HOUR_MS);
        String token = jwtService.generateToken("legacy@orynx.io");

        assertThat(jwtService.extractUserId(token)).isNull();
    }

    @Test
    @DisplayName("Should reject token when validated against mismatched email")
    void shouldRejectTokenWhenEmailDoesNotMatch() {
        JwtService jwtService = newRs256Service(ONE_HOUR_MS);
        String token = jwtService.generateToken("user1@orynx.io");

        assertThat(jwtService.isTokenValid(token, "user2@orynx.io")).isFalse();
    }

    @Test
    @DisplayName("Should reject token signed with a different RSA keypair")
    void shouldRejectTokenSignedWithDifferentKey() {
        KeyPair kpA = AuthSigningKeyManager.generateRsaKeyPair();
        KeyPair kpB = AuthSigningKeyManager.generateRsaKeyPair();
        JwtService serviceA = new JwtService(
                new AuthSigningKeyManager("shared-kid", (RSAPrivateKey) kpA.getPrivate(), (RSAPublicKey) kpA.getPublic()),
                ONE_HOUR_MS,
                new AuthSecurityProperties()
        );
        JwtService serviceB = new JwtService(
                new AuthSigningKeyManager("shared-kid", (RSAPrivateKey) kpB.getPrivate(), (RSAPublicKey) kpB.getPublic()),
                ONE_HOUR_MS,
                new AuthSecurityProperties()
        );

        String tokenFromA = serviceA.generateToken("alice@orynx.io");

        assertThrows(SignatureException.class, () -> serviceB.extractEmail(tokenFromA));
        assertThat(serviceB.isTokenValid(tokenFromA, "alice@orynx.io")).isFalse();
    }

    @Test
    @DisplayName("Should reject expired token")
    void shouldRejectExpiredToken() {
        JwtService jwtService = newRs256Service(1L);
        String token = jwtService.generateToken("expired@orynx.io");

        try {
            Thread.sleep(15L);
        } catch (InterruptedException ignored) {}

        assertThrows(ExpiredJwtException.class, () -> jwtService.extractEmail(token));
        assertThat(jwtService.isTokenValid(token, "expired@orynx.io")).isFalse();
    }

    @Test
    @DisplayName("Should fail fast when no private key is configured and ephemeral dev key is disabled")
    void shouldFailFastWhenPrivateKeyMissingAndDevModeDisabled() {
        AuthSecurityProperties props = new AuthSecurityProperties();
        props.getJwt().setEphemeralDevKeyEnabled(false);

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> new AuthSigningKeyManager(props, null)
        );
        assertThat(ex.getMessage()).contains("RS256 private signing key is required");
    }

    @Test
    @DisplayName("Should fail fast when expiration is zero or negative")
    void shouldFailFastWhenExpirationIsInvalid() {
        KeyPair kp = AuthSigningKeyManager.generateRsaKeyPair();
        AuthSigningKeyManager km = new AuthSigningKeyManager("test-key-1", (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());

        IllegalStateException zeroEx = assertThrows(
                IllegalStateException.class,
                () -> new JwtService(km, 0L, new AuthSecurityProperties())
        );
        assertThat(zeroEx.getMessage()).contains("must be positive");

        IllegalStateException negEx = assertThrows(
                IllegalStateException.class,
                () -> new JwtService(km, -5000L, new AuthSecurityProperties())
        );
        assertThat(negEx.getMessage()).contains("must be positive");
    }
}
