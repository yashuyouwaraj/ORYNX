package com.orynx.orchestrator.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.config.annotation.CorsRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorsConfigTest {

    @Test
    void honorsConfiguredAllowedOriginsCsv() {
        CorsConfig config = new CorsConfig();
        ReflectionTestUtils.setField(
                config,
                "allowedOrigins",
                "http://localhost:3000, http://localhost:3001, http://127.0.0.1:3001"
        );
        CorsRegistry registry = new CorsRegistry();
        config.addCorsMappings(registry);
        var configs = (java.util.Map<String, org.springframework.web.cors.CorsConfiguration>)
                ReflectionTestUtils.invokeMethod(registry, "getCorsConfigurations");
        var cors = configs.get("/api/**");
        assertEquals(3, cors.getAllowedOrigins().size());
        assertTrue(cors.getAllowedOrigins().contains("http://localhost:3001"));
        assertTrue(cors.getAllowedOrigins().contains("http://127.0.0.1:3001"));
    }
}
