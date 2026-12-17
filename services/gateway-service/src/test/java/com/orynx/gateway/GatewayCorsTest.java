package com.orynx.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "orynx.jwt.revocation.enabled=false"
        }
)
@AutoConfigureWebTestClient
class GatewayCorsTest {

    @Autowired
    private WebTestClient webTestClient;

    @Test
    void allowsCorsPreflightForFrontendOriginOnProtectedEndpoints() {
        for (String path : List.of(
                "/api/v1/analytics",
                "/api/v1/performance",
                "/api/v1/performance/summary",
                "/api/v1/performance/health",
                "/api/v1/workflows",
                "/api/v1/capabilities",
                "/api/v1/users/login"
        )) {
            webTestClient.options()
                    .uri("http://localhost:8080" + path)
                    .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization, Content-Type, traceparent, X-Request-ID, X-Correlation-ID")
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000")
                    .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
        }
    }

    @Test
    void rejectsCorsPreflightForDisallowedOrigin() {
        webTestClient.options()
                .uri("http://localhost:8080/api/v1/workflows")
                .header(HttpHeaders.ORIGIN, "https://evil.example.com")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .exchange()
                .expectStatus().isForbidden()
                .expectHeader().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN);
    }

    @Test
    void includesCorsHeadersOnUnauthorizedResponsesForAllowedOrigin() {
        webTestClient.get()
                .uri("http://localhost:8080/api/v1/analytics")
                .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000")
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
    }

    @Test
    void includesBaselineSecurityHeaders() {
        webTestClient.get()
                .uri("http://localhost:8080/api/v1/analytics")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectHeader().valueEquals("Referrer-Policy", "strict-origin-when-cross-origin")
                .expectHeader().valueEquals("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
    }
}
