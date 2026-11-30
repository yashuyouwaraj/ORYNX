package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityMetrics;
import com.orynx.auth.security.AuthSecurityProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.SigningKeyResolverAdapter;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;
    public static final String REQUIRED_ALGORITHM = SignatureAlgorithm.RS256.getValue();
    public static final String LEGACY_ALGORITHM = SignatureAlgorithm.HS256.getValue();

    @Value("${jwt.secret:}")
    private String secret = "";

    @Value("${jwt.expiration:3600000}")
    private long expiration = 3600000L;

    private AuthSecurityProperties securityProperties = new AuthSecurityProperties();
    private AuthSigningKeyManager signingKeyManager;
    private AuthSecurityMetrics metrics;

    public JwtService() {}

    public JwtService(AuthSigningKeyManager signingKeyManager, long expiration, AuthSecurityProperties securityProperties) {
        this.signingKeyManager = signingKeyManager;
        this.expiration = expiration;
        this.securityProperties = securityProperties != null ? securityProperties : new AuthSecurityProperties();
        validateConfiguration();
    }

    @Autowired(required = false)
    public void setSecurityProperties(AuthSecurityProperties securityProperties) {
        if (securityProperties != null) {
            this.securityProperties = securityProperties;
        }
    }

    @Autowired(required = false)
    public void setSigningKeyManager(AuthSigningKeyManager signingKeyManager) {
        this.signingKeyManager = signingKeyManager;
    }

    @Autowired(required = false)
    public void setMetrics(AuthSecurityMetrics metrics) {
        this.metrics = metrics;
    }

    @PostConstruct
    public void validateConfiguration() {
        if (expiration <= 0) {
            throw new IllegalStateException("JWT expiration property 'jwt.expiration' must be positive.");
        }
        AuthSecurityProperties.Jwt jwtCfg = securityProperties.getJwt();
        if (signingKeyManager == null) {
            signingKeyManager = new AuthSigningKeyManager(securityProperties, metrics);
        }
        if (jwtCfg.isLegacyHs256Enabled()) {
            if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH) {
                throw new IllegalStateException(
                        "Legacy HS256 migration mode enabled, but 'jwt.secret' is shorter than " + MIN_SECRET_BYTE_LENGTH + " bytes."
                );
            }
        }
    }

    public String generateToken(String email) {
        return generateToken(email, null);
    }

    public String generateToken(String email, Long userId) {
        return generateToken(email, userId, null);
    }

    public String generateToken(String email, Long userId, String role) {
        if (signingKeyManager == null) {
            validateConfiguration();
        }
        AuthSigningKeyManager.ActiveSigningKey active = signingKeyManager.getActiveSigningKey();
        Date now = new Date();
        AuthSecurityProperties.Jwt jwtCfg = securityProperties.getJwt();

        JwtBuilder builder = Jwts.builder()
                .setHeaderParam("typ", "JWT")
                .setHeaderParam("kid", active.kid())
                .setId(UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuedAt(now)
                .setExpiration(new Date(now.getTime() + expiration))
                .claim("token_type", "user");

        if (jwtCfg.getIssuer() != null && !jwtCfg.getIssuer().isBlank()) {
            builder.setIssuer(jwtCfg.getIssuer().trim());
        }
        if (jwtCfg.getAudience() != null && !jwtCfg.getAudience().isBlank()) {
            builder.setAudience(jwtCfg.getAudience().trim());
        }
        if (userId != null) {
            builder.claim("userId", userId);
        }
        if (role != null && !role.isBlank()) {
            builder.claim("role", role.trim());
        }

        return builder.signWith(active.privateKey(), SignatureAlgorithm.RS256).compact();
    }

    /**
     * Parses and cryptographically validates a JWT, enforcing exact RS256 algorithm pinning
     * (and optional explicit HS256 migration mode only when configured), kid lookup,
     * expiration, issued-at, subject, jti, and issuer/audience consistency.
     */
    public Claims parseAndValidateClaims(String token) {
        if (token == null || token.isBlank()) {
            recordFailure("malformed");
            throw new MalformedJwtException("JWT token must not be blank");
        }
        if (signingKeyManager == null) {
            validateConfiguration();
        }
        AuthSecurityProperties.Jwt jwtCfg = securityProperties.getJwt();
        long skew = Math.max(0L, jwtCfg.getClockSkewSeconds());

        try {
            Jws<Claims> jws = Jwts.parserBuilder()
                    .setAllowedClockSkewSeconds(skew)
                    .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                        @Override
                        public Key resolveSigningKey(JwsHeader header, Claims claims) {
                            String alg = header != null ? header.getAlgorithm() : null;
                            if (REQUIRED_ALGORITHM.equals(alg)) {
                                String kid = header.getKeyId();
                                if (kid == null || kid.isBlank()) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("JWT missing required kid header");
                                }
                                RSAPublicKey pub = signingKeyManager.getVerificationKey(kid);
                                if (pub == null) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("Unknown JWT kid: " + kid);
                                }
                                return pub;
                            }
                            if (LEGACY_ALGORITHM.equals(alg) && jwtCfg.isLegacyHs256Enabled()) {
                                return getLegacyHmacKey();
                            }
                            recordFailure("unsupported_alg");
                            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
                        }
                    })
                    .build()
                    .parseClaimsJws(token.trim());

            Claims claims = jws.getBody();
            if (claims.getExpiration() == null) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT expiration claim");
            }
            if (claims.getIssuedAt() == null) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT issued-at claim");
            }
            Instant maxIat = Instant.now().plusSeconds(skew);
            if (claims.getIssuedAt().toInstant().isAfter(maxIat)) {
                recordFailure("malformed");
                throw new IncorrectClaimException(jws.getHeader(), claims, "JWT issued-at is in the future");
            }
            if (claims.getSubject() == null || claims.getSubject().isBlank()) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT subject claim");
            }
            if (claims.getId() == null || claims.getId().isBlank()) {
                recordFailure("missing_claims");
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT jti claim");
            }

            String expectedIss = jwtCfg.getIssuer();
            String actualIss = claims.getIssuer();
            if (expectedIss != null && !expectedIss.isBlank()) {
                if (actualIss != null && !expectedIss.trim().equals(actualIss)) {
                    recordFailure("invalid_issuer");
                    throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
                }
                if (jwtCfg.isRequireIssuerAudience() && (actualIss == null || actualIss.isBlank())) {
                    recordFailure("invalid_issuer");
                    throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT issuer");
                }
            }

            String expectedAud = jwtCfg.getAudience();
            String actualAud = claims.getAudience();
            if (expectedAud != null && !expectedAud.isBlank()) {
                if (actualAud != null && !expectedAud.trim().equals(actualAud)) {
                    recordFailure("invalid_audience");
                    throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
                }
                if (jwtCfg.isRequireIssuerAudience() && (actualAud == null || actualAud.isBlank())) {
                    recordFailure("invalid_audience");
                    throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT audience");
                }
            }

            return claims;
        } catch (ExpiredJwtException ex) {
            recordFailure("expired");
            throw ex;
        } catch (SignatureException ex) {
            recordFailure("invalid_signature");
            throw ex;
        } catch (MalformedJwtException ex) {
            recordFailure("malformed");
            throw ex;
        }
    }

    public Long extractUserId(String token) {
        return extractUserIdFromClaims(parseAndValidateClaims(token));
    }

    public static Long extractUserIdFromClaims(Claims claims) {
        if (claims == null) {
            return null;
        }
        Object userId = claims.get("userId");
        if (userId instanceof Number number) {
            return number.longValue();
        } else if (userId != null) {
            try {
                return Long.parseLong(userId.toString());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    public String extractEmail(String token) {
        return parseAndValidateClaims(token).getSubject();
    }

    public String extractJti(String token) {
        return parseAndValidateClaims(token).getId();
    }

    public Instant extractIssuedAt(String token) {
        Date iat = parseAndValidateClaims(token).getIssuedAt();
        return iat != null ? iat.toInstant() : null;
    }

    public boolean isTokenValid(String token, String email) {
        try {
            Claims claims = parseAndValidateClaims(token);
            String subject = claims.getSubject();
            return subject != null && subject.equals(email);
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    private Key getLegacyHmacKey() {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH) {
            throw new UnsupportedJwtException("Legacy HS256 secret is not configured");
        }
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    private void recordFailure(String reason) {
        if (metrics != null) {
            metrics.recordJwtValidationFailure(reason);
        }
    }
}
