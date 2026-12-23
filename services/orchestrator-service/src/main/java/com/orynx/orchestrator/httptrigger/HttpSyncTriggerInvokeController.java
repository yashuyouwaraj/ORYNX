package com.orynx.orchestrator.httptrigger;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Synchronous HTTP request/response trigger invocation endpoint.
 * Kept strictly separate from asynchronous /api/v1/webhooks/ingest/{triggerKey}.
 */
@RestController
@RequestMapping("/api/v1/http-triggers/invoke")
public class HttpSyncTriggerInvokeController {

    private final HttpSyncTriggerService service;

    public HttpSyncTriggerInvokeController(HttpSyncTriggerService service) {
        this.service = service;
    }

    @RequestMapping(
            value = "/{triggerKey}",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH}
    )
    public ResponseEntity<Map<String, Object>> invoke(
            @PathVariable String triggerKey,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletRequest request
    ) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name.toLowerCase(), request.getHeader(name));
        }
        Map<String, String> queryParams = new LinkedHashMap<>();
        request.getParameterMap().forEach((k, v) -> {
            if (v != null && v.length > 0) {
                queryParams.put(k, v[0]);
            }
        });
        return service.invoke(triggerKey, request.getMethod(), headers, queryParams, rawBody);
    }
}
