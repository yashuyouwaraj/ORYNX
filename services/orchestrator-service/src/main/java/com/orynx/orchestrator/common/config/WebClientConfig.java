package com.orynx.orchestrator.common.config;

import com.orynx.orchestrator.common.filter.RequestLoggingFilter;
import com.orynx.orchestrator.common.security.UserContext;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    @Value("${orynx.internal.service-auth-token:}")
    private String internalServiceAuthToken;

    @Bean
    public WebClient.Builder webClientBuilder(){
        return WebClient.builder()
                .filter((request, next) -> {
                    ClientRequest.Builder builder = ClientRequest.from(request);
                    String requestId = MDC.get(RequestLoggingFilter.REQUEST_ID_MDC_KEY);
                    if (requestId != null && !requestId.isBlank()
                            && !request.headers().containsKey("X-Request-ID")) {
                        builder.header("X-Request-ID", requestId);
                    }
                    String bearerToken = UserContext.getBearerToken();
                    if (bearerToken != null && !bearerToken.isBlank()
                            && !request.headers().containsKey(HttpHeaders.AUTHORIZATION)) {
                        builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearerToken);
                    } else if (internalServiceAuthToken != null && !internalServiceAuthToken.isBlank()
                            && !request.headers().containsKey("X-Service-Auth")) {
                        builder.header("X-Service-Auth", internalServiceAuthToken);
                    }
                    return next.exchange(builder.build());
                });
    }
}
