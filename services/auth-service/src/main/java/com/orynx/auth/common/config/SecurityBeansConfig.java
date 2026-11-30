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
            @Autowired(required = false) AuthSecurityMetrics metrics
    ) {
        return new AuthSigningKeyManager(securityProperties, metrics);
    }
}
