package com.orynx.auth.auth;

import com.orynx.auth.kafka.KafkaProducer;
import com.orynx.auth.security.AuthSecurityProperties;
import com.orynx.auth.user.User;
import com.orynx.auth.user.UserRepository;
import com.orynx.auth.user.UserService;
import com.orynx.auth.user.dto.LoginRequest;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.security.KeyPair;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class Step34AuthJwtRoleClaimTest {

    private static JwtService newRs256Service() {
        KeyPair kp = AuthSigningKeyManager.generateRsaKeyPair();
        AuthSigningKeyManager km = new AuthSigningKeyManager("step34-kid", (RSAPrivateKey) kp.getPrivate(), (RSAPublicKey) kp.getPublic());
        return new JwtService(km, 3_600_000L, new AuthSecurityProperties());
    }

    @Test
    void generateToken_emitsRoleClaimAndPreservesBackwardCompatibleOverloads() {
        JwtService jwtService = newRs256Service();

        String adminToken = jwtService.generateToken("admin@orynx.local", 1L, "ADMIN");
        Claims adminClaims = jwtService.parseAndValidateClaims(adminToken);
        assertThat(adminClaims.getSubject()).isEqualTo("admin@orynx.local");
        assertThat(jwtService.extractUserId(adminToken)).isEqualTo(1L);
        assertThat(adminClaims.get("role")).isEqualTo("ADMIN");

        String legacyTwoArg = jwtService.generateToken("user@orynx.local", 2L);
        Claims legacyClaims = jwtService.parseAndValidateClaims(legacyTwoArg);
        assertThat(legacyClaims.getSubject()).isEqualTo("user@orynx.local");
        assertThat(jwtService.extractUserId(legacyTwoArg)).isEqualTo(2L);
        assertThat(legacyClaims.get("role")).isNull();

        String legacyOneArg = jwtService.generateToken("legacy@orynx.local");
        assertThat(jwtService.extractEmail(legacyOneArg)).isEqualTo("legacy@orynx.local");
        assertThat(jwtService.parseAndValidateClaims(legacyOneArg).get("role")).isNull();
    }

    @Test
    void userServiceLogin_includesUserRoleInIssuedJwt() {
        UserRepository userRepository = mock(UserRepository.class);
        KafkaProducer kafkaProducer = mock(KafkaProducer.class);
        PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
        JwtService jwtService = newRs256Service();
        UserService userService = new UserService(userRepository, kafkaProducer, passwordEncoder, jwtService);

        User adminUser = User.builder()
                .id(77L)
                .email("ops@orynx.local")
                .password("$2a$encoded")
                .role("ADMIN")
                .build();
        when(userRepository.findByEmail("ops@orynx.local")).thenReturn(Optional.of(adminUser));
        when(passwordEncoder.matches("secret-pass", "$2a$encoded")).thenReturn(true);

        LoginRequest req = new LoginRequest();
        req.setEmail("ops@orynx.local");
        req.setPassword("secret-pass");

        String token = userService.login(req);
        Claims claims = jwtService.parseAndValidateClaims(token);
        assertThat(claims.getSubject()).isEqualTo("ops@orynx.local");
        assertThat(((Number) claims.get("userId")).longValue()).isEqualTo(77L);
        assertThat(claims.get("role")).isEqualTo("ADMIN");
    }
}
