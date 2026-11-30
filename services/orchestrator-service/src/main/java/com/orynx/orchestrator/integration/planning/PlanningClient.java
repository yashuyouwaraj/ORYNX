package com.orynx.orchestrator.integration.planning;

import com.orynx.orchestrator.ai.dto.AiWorkflowRequest;
import com.orynx.orchestrator.ai.dto.AiWorkflowResponse;
import com.orynx.orchestrator.common.observability.ObservabilitySanitizer;
import com.orynx.orchestrator.common.observability.TraceContextSupport;
import com.orynx.orchestrator.integration.planning.config.PlanningServiceProperties;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

@Component
@RequiredArgsConstructor
public class PlanningClient {
    private final PlanningServiceProperties properties;

    private final WebClient.Builder webClientBuilder;

    public AiWorkflowResponse generateWorkflowPlan(String goal) {

        AiWorkflowRequest request = new AiWorkflowRequest();
        request.setGoal(goal);

        String requestId = ObservabilitySanitizer.sanitizeCorrelationId(MDC.get("requestId"));
        String correlationId = ObservabilitySanitizer.sanitizeCorrelationId(MDC.get("correlationId"));
        String traceparent = TraceContextSupport.resolveOutgoingTraceparent();

        return webClientBuilder
                .baseUrl(properties.getUrl())
                .build()
                .post()
                .uri("/api/v1/plans")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    if (requestId != null) {
                        headers.set("X-Request-ID", requestId);
                    }
                    if (correlationId != null) {
                        headers.set("X-Correlation-ID", correlationId);
                    }
                    if (traceparent != null) {
                        headers.set(TraceContextSupport.TRACEPARENT_HEADER, traceparent);
                    }
                })
                .bodyValue(request)
                .retrieve()
                .onStatus(
                        HttpStatusCode::isError,
                        ClientResponse::createException
                )
                .bodyToMono(AiWorkflowResponse.class)
                .block();
    }
}
