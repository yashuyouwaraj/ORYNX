package com.orynx.realtime.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.SigningKeyResolverAdapter;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;

@Service
public class RealtimeJwtService {

    public static final int MIN_SECRET_BYTE_LENGTH = 32;

    private final RealtimeJwksKeyResolver jwksKeyResolver;
    private final RealtimeRedisRevocationService revocationService;
    private final MeterRegistry meterRegistry;
    private final String expectedIssuer;
    private final String expectedAudience;
    private final long clockSkewSeconds;
    private final boolean legacyHs256Enabled;
    private final String legacySecret;

    @Autowired
    public RealtimeJwtService(
            @Value("${orynx.jwt.jwks-uri:http://localhost:8081/.well-known/jwks.json}") String jwksUri,
            @Value("${orynx.jwt.jwks-allowed-hosts:auth-service,localhost,127.0.0.1}") String jwksAllowedHosts,
            @Value("${orynx.jwt.jwks-cache-ttl-seconds:300}") long jwksCacheTtlSeconds,
            @Value("${orynx.jwt.jwks-min-refresh-interval-seconds:10}") long jwksMinRefreshIntervalSeconds,
            @Value("${orynx.jwt.public-key-pem:}") String staticPublicKeyPem,
            @Value("${orynx.jwt.public-key-kid:orynx-key-1}") String staticKid,
            @Value("${orynx.jwt.issuer:orynx-auth}") String expectedIssuer,
            @Value("${orynx.jwt.audience:orynx-platform}") String expectedAudience,
            @Value("${orynx.jwt.clock-skew-seconds:0}") long clockSkewSeconds,
            @Value("${orynx.jwt.legacy-hs256.enabled:false}") boolean legacyHs256Enabled,
            @Value("${jwt.secret:}") String legacySecret,
            @Autowired(required = false) RealtimeRedisRevocationService revocationService,
            @Autowired(required = false) MeterRegistry meterRegistry
    ) {
        this.jwksKeyResolver = new RealtimeJwksKeyResolver(
                jwksUri,
                jwksAllowedHosts,
                jwksCacheTtlSeconds,
                jwksMinRefreshIntervalSeconds,
                staticPublicKeyPem,
                staticKid,
                meterRegistry
        );
        this.revocationService = revocationService;
        this.meterRegistry = meterRegistry;
        this.expectedIssuer = expectedIssuer;
        this.expectedAudience = expectedAudience;
        this.clockSkewSeconds = clockSkewSeconds;
        this.legacyHs256Enabled = legacyHs256Enabled;
        this.legacySecret = legacySecret;
    }

    public RealtimeJwtService(
            RealtimeJwksKeyResolver jwksKeyResolver,
            RealtimeRedisRevocationService revocationService
    ) {
        this.jwksKeyResolver = jwksKeyResolver;
        this.revocationService = revocationService;
        this.meterRegistry = null;
        this.expectedIssuer = "orynx-auth";
        this.expectedAudience = "orynx-platform";
        this.clockSkewSeconds = 0L;
        this.legacyHs256Enabled = false;
        this.legacySecret = "";
    }

    public Claims parseAndValidateToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            recordFailure("malformed");
            throw new IllegalArgumentException("Token must not be blank");
        }
        if (jwksKeyResolver == null && (!legacyHs256Enabled || legacySecret == null
                || legacySecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTE_LENGTH)) {
            throw new IllegalStateException("JWT verification keys are not configured securely");
        }

        long skew = Math.max(0L, clockSkewSeconds);
        String resolvedIssuer = (expectedIssuer != null && !expectedIssuer.isBlank()) ? expectedIssuer.trim() : "orynx-auth";
        String resolvedAudience = (expectedAudience != null && !expectedAudience.isBlank()) ? expectedAudience.trim() : "orynx-platform";

        try {
            Jws<Claims> jws = Jwts.parserBuilder()
                    .setAllowedClockSkewSeconds(skew)
                    .setSigningKeyResolver(new SigningKeyResolverAdapter() {
                        @Override
                        public Key resolveSigningKey(JwsHeader header, Claims claims) {
                            String alg = header != null ? header.getAlgorithm() : null;
                            if (SignatureAlgorithm.RS256.getValue().equals(alg)) {
                                String kid = header.getKeyId();
                                if (kid == null || kid.isBlank()) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("JWT missing required kid header");
                                }
                                RSAPublicKey pub = jwksKeyResolver != null ? jwksKeyResolver.resolveKey(kid) : null;
                                if (pub == null) {
                                    recordFailure("unknown_kid");
                                    throw new UnsupportedJwtException("Unknown JWT kid: " + kid);
                                }
                                return pub;
                            }
                            if (SignatureAlgorithm.HS256.getValue().equals(alg) && legacyHs256Enabled
                                    && legacySecret != null && legacySecret.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTE_LENGTH) {
                                return Keys.hmacShaKeyFor(legacySecret.getBytes(StandardCharsets.UTF_8));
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
            if (!resolvedIssuer.equals(claims.getIssuer())) {
                recordFailure("invalid_issuer");
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT issuer");
            }
            if (!resolvedAudience.equals(claims.getAudience())) {
                recordFailure("invalid_audience");
                throw new IncorrectClaimException(jws.getHeader(), claims, "Invalid JWT audience");
            }
            Long userId = extractUserId(claims);
            Date iat = claims.getIssuedAt();
            Instant issuedAt = iat != null ? iat.toInstant() : null;

            if (revocationService != null) {
                RealtimeRedisRevocationService.Status status =
                        revocationService.checkRevocation(claims.getId(), userId, issuedAt);
                if (status != RealtimeRedisRevocationService.Status.VALID) {
                    recordFailure(status == RealtimeRedisRevocationService.Status.REVOKED ? "revoked" : "revocation_unavailable");
                    throw new JwtException("JWT token is revoked or revocation store unavailable");
                }
            }
            return claims;
        } catch (ExpiredJwtException ex) {
            recordFailure("expired");
            throw ex;
        } catch (SignatureException ex) {
            recordFailure("signature");
            throw ex;
        } catch (MalformedJwtException ex) {
            recordFailure("malformed");
            throw ex;
        }
    }

    public static Long extractUserId(Claims claims) {
        Object claim = claims.get("userId");
        if (claim == null) {
            throw new IllegalArgumentException("Token missing required userId claim");
        }
        if (claim instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(claim.toString().trim());
    }

    private void recordFailure(String reason) {
        if (meterRegistry != null) {
            Counter.builder("orynx.jwt.validation.failures")
                    .tag("service", "realtime-service")
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
