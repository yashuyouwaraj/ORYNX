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
        private boolean requireIssuerAudience = false;
        private long clockSkewSeconds = 0L;
    }
}
