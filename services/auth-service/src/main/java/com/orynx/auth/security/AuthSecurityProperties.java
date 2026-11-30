package com.orynx.auth.security;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Step 36: Configuration properties for ADMIN bootstrap, login abuse protection,
 * password policy, and JWT claim validation in auth-service.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "orynx.auth")
public class AuthSecurityProperties {

    private Bootstrap bootstrap = new Bootstrap();
    private Abuse abuse = new Abuse();
    private Password password = new Password();
    private Jwt jwt = new Jwt();
    private Revocation revocation = new Revocation();

    @Getter
    @Setter
    public static class Bootstrap {
        private boolean enabled = false;
        private String email = "";
        private String password = "";
    }

    @Getter
    @Setter
    public static class Abuse {
        private boolean enabled = true;
        private int maxFailedAttempts = 5;
        private int ipMaxFailedAttempts = 20;
        private long windowSeconds = 900L;
        private long baseLockoutSeconds = 60L;
        private long maxLockoutSeconds = 900L;
    }

    @Getter
    @Setter
    public static class Password {
        private int minLength = 12;
        private int maxBytes = 72;
    }

    @Getter
    @Setter
    public static class Jwt {
        private String issuer = "orynx-auth";
        private String audience = "orynx-platform";
        private boolean requireIssuerAudience = true;
        private long clockSkewSeconds = 0L;
        private String activeKeyId = "orynx-key-1";
        private String privateKeyPem = "";
        private String privateKeyPath = "";
        private String publicKeyPem = "";
        private String publicKeyPath = "";
        private java.util.Map<String, String> additionalPublicKeys = new java.util.LinkedHashMap<>();
        private boolean ephemeralDevKeyEnabled = false;
        private long jwksCacheMaxAgeSeconds = 300L;
        private boolean legacyHs256Enabled = false;
    }

    @Getter
    @Setter
    public static class Revocation {
        private boolean redisEnabled = true;
        private boolean redisFailClosed = true;
        private String redisKeyPrefix = "orynx:auth:revoked:";
        private long userValidAfterTtlSeconds = 3660L;
    }
}
