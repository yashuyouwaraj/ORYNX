package com.orynx.orchestrator.common.observability.dto;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

@Getter
@Builder
public class ObservabilityOverviewResponse {
    private final String environment;
    private final boolean tracingAgentEnabled;
    private final String otlpProtocol;
    private final String samplingStrategy;
    private final long totalWorkflows;
    private final long runningWorkflows;
    private final long completedWorkflows;
    private final long failedWorkflows;
    private final long totalEvents;
    private final long tracedEvents;
    private final long failureEvents;
    private final List<ServiceObservabilityStatus> services;

    @Getter
    @Builder
    public static class ServiceObservabilityStatus {
        private final String name;
        private final String role;
        private final String telemetryStatus;
        private final String statusSource;
        private final boolean liveHealthChecked;
    }
}
