package com.orynx.orchestrator.connector;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/connectors/ingress")
@RequiredArgsConstructor
public class ConnectorIngressController {

    private final ConnectorService connectorService;

    @PostMapping("/github/{subscriptionKey}")
    public ResponseEntity<?> ingestGitHub(
            @PathVariable("subscriptionKey") String subscriptionKey,
            HttpServletRequest request,
            @RequestBody(required = false) byte[] rawBody
    ) {
        return handleWebhook(ConnectorProviderType.GITHUB, subscriptionKey, request, rawBody);
    }

    @PostMapping("/slack/{subscriptionKey}")
    public ResponseEntity<?> ingestSlack(
            @PathVariable("subscriptionKey") String subscriptionKey,
            HttpServletRequest request,
            @RequestBody(required = false) byte[] rawBody
    ) {
        return handleWebhook(ConnectorProviderType.SLACK, subscriptionKey, request, rawBody);
    }

    private ResponseEntity<?> handleWebhook(
            ConnectorProviderType provider,
            String subscriptionKey,
            HttpServletRequest request,
            byte[] rawBody
    ) {
        Map<String, String> headers = extractHeaders(request);
        ConnectorProviderHandler.WebhookHandleResult result =
                connectorService.processWebhookIngress(provider, subscriptionKey, headers, rawBody);

        if (result.challengeResponse()) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(result.challengeBody());
        }

        if ("DUPLICATE".equals(result.ignoreReason())) {
            Long existingExecId = parseExecId(result.challengeBody());
            return ResponseEntity.ok(new ConnectorDtos.IngressResponse(
                    "DUPLICATE",
                    result.normalizedEvent() != null ? result.normalizedEvent().externalEventId() : null,
                    existingExecId,
                    true,
                    "Duplicate delivery ignored"
            ));
        }

        if (!result.accepted()) {
            return ResponseEntity.ok(new ConnectorDtos.IngressResponse(
                    "IGNORED",
                    null,
                    null,
                    false,
                    result.ignoreReason() != null ? result.ignoreReason() : "Event ignored"
            ));
        }

        Long execId = parseExecId(result.challengeBody());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new ConnectorDtos.IngressResponse(
                result.ignoreReason() != null ? result.ignoreReason() : "ACCEPTED",
                result.normalizedEvent() != null ? result.normalizedEvent().externalEventId() : null,
                execId,
                false,
                "Event accepted for durable execution"
        ));
    }

    private static Map<String, String> extractHeaders(HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, request.getHeader(name));
        }
        return headers;
    }

    private static Long parseExecId(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
