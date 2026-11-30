package com.orynx.orchestrator.common.observability;

import com.orynx.orchestrator.common.observability.dto.ObservabilityOverviewResponse;
import com.orynx.orchestrator.common.observability.dto.TraceCorrelationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/observability")
@RequiredArgsConstructor
public class ObservabilityController {

    private final ObservabilityService observabilityService;

    @GetMapping("/overview")
    public ObservabilityOverviewResponse getOverview() {
        return observabilityService.getOverview();
    }

    @GetMapping("/traces/{traceId}")
    public TraceCorrelationResponse getTraceCorrelation(@PathVariable String traceId) {
        return observabilityService.getTraceCorrelation(traceId);
    }
}
