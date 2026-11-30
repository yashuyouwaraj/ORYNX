package com.orynx.auth.common.config;

import com.orynx.auth.auth.AuthSigningKeyManager;
import com.orynx.auth.security.AuthSecurityMetrics;
import com.orynx.auth.security.AuthSecurityProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class SecurityBeansConfig {
    @Bean
    public PasswordEncoder passwordEncoder(){
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthSigningKeyManager authSigningKeyManager(
            AuthSecurityProperties securityProperties,
            @Autowired(required = false) AuthSecurityMetrics metrics,
            @Autowired(required = false) org.springframework.core.env.Environment environment
    ) {
        boolean prodActive = false;
        if (environment != null) {
            for (String profile : environment.getActiveProfiles()) {
                if ("prod".equalsIgnoreCase(profile) || "production".equalsIgnoreCase(profile)) {
                    prodActive = true;
                    break;
                }
            }
        }
        return new AuthSigningKeyManager(securityProperties, metrics, prodActive);
    }
}
