package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityProperties;
import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;
    public static final String REQUIRED_ALGORITHM = SignatureAlgorithm.HS256.getValue();

    @Value("${jwt.secret}")
    private String secret;

    @Value("${jwt.expiration:3600000}")
    private long expiration;

    private AuthSecurityProperties securityProperties = new AuthSecurityProperties();

    public JwtService() {}

    public JwtService(String secret, long expiration) {
        this(secret, expiration, new AuthSecurityProperties());
    }

    public JwtService(String secret, long expiration, AuthSecurityProperties securityProperties) {
        this.secret = secret;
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

    @PostConstruct
    public void validateConfiguration() {
        if (secret == null || secret.trim().isEmpty()) {
            throw new IllegalStateException("JWT secret configuration 'jwt.secret' must not be blank.");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH) {
            throw new IllegalStateException(
                    "JWT secret must be at least 256 bits (" + MIN_SECRET_BYTE_LENGTH + " bytes) for HS-256 algorithm."
            );
        }
        if (expiration <= 0) {
            throw new IllegalStateException("JWT expiration property 'jwt.expiration' must be positive.");
        }
    }

    public String generateToken(String email) {
        return generateToken(email, null);
    }

    public String generateToken(String email, Long userId) {
        return generateToken(email, userId, null);
    }

    public String generateToken(String email, Long userId, String role) {
        Key key = getSigningKey();
        Date now = new Date();
        AuthSecurityProperties.Jwt jwtCfg = securityProperties.getJwt();

        JwtBuilder builder = Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuedAt(now)
                .setExpiration(new Date(now.getTime() + expiration));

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

        return builder.signWith(key, SignatureAlgorithm.HS256).compact();
    }

    /**
     * Parses and cryptographically validates a JWT, enforcing exact HS256 algorithm,
     * expiration with bounded clock skew, and issuer/audience consistency.
     */
    public Claims parseAndValidateClaims(String token) {
        if (token == null || token.isBlank()) {
            throw new MalformedJwtException("JWT token must not be blank");
        }
        AuthSecurityProperties.Jwt jwtCfg = securityProperties.getJwt();
        long skew = Math.max(0L, jwtCfg.getClockSkewSeconds());

        Jws<Claims> jws = Jwts.parserBuilder()
                .setSigningKey(getSigningKey())
                .setAllowedClockSkewSeconds(skew)
                .build()
                .parseClaimsJws(token.trim());

        String alg = jws.getHeader() != null ? jws.getHeader().getAlgorithm() : null;
        if (!REQUIRED_ALGORITHM.equals(alg)) {
            throw new UnsupportedJwtException("Unsupported JWT signing algorithm: " + alg);
        }

        Claims claims = jws.getBody();
        if (claims.getExpiration() == null) {
            throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT expiration claim");
        }
        String expectedIss = jwtCfg.getIssuer();
        String actualIss = claims.getIssuer();
        if (expectedIss != null && !expectedIss.isBlank()) {
            if (actualIss != null && !expectedIss.trim().equals(actualIss)) {
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
            }
            if (jwtCfg.isRequireIssuerAudience() && (actualIss == null || actualIss.isBlank())) {
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT issuer");
            }
        }

        String expectedAud = jwtCfg.getAudience();
        String actualAud = claims.getAudience();
        if (expectedAud != null && !expectedAud.isBlank()) {
            if (actualAud != null && !expectedAud.trim().equals(actualAud)) {
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
            }
            if (jwtCfg.isRequireIssuerAudience() && (actualAud == null || actualAud.isBlank())) {
                throw new MissingClaimException(jws.getHeader(), claims, "Missing required JWT audience");
            }
        }

        return claims;
    }

    public Long extractUserId(String token) {
        Claims claims = parseAndValidateClaims(token);
        return extractUserIdFromClaims(claims);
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

    public Instant extractExpiration(String token) {
        Date exp = parseAndValidateClaims(token).getExpiration();
        return exp != null ? exp.toInstant() : null;
    }

    public boolean isTokenValid(String token, String email) {
        String extractedEmail = extractEmail(token);
        return extractedEmail != null && extractedEmail.equals(email) && !isTokenExpired(token);
    }

    public boolean isTokenExpired(String token) {
        Date expirationDate = parseAndValidateClaims(token).getExpiration();
        return expirationDate.before(new Date());
    }

    private Key getSigningKey() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }
}
