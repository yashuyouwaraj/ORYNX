package com.orynx.orchestrator.common.observability;

import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.common.observability.dto.ObservabilityOverviewResponse;
import com.orynx.orchestrator.common.observability.dto.TraceCorrelationResponse;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.event.ExecutionEvent;
import com.orynx.orchestrator.workflow.event.ExecutionEventRepository;
import com.orynx.orchestrator.workflow.event.ExecutionTimelineService;
import com.orynx.orchestrator.workflow.event.dto.ExecutionTimelineResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Service
public class ObservabilityService {

    private final WorkflowRepository workflowRepository;
    private final ExecutionEventRepository executionEventRepository;
    private final MeterRegistry meterRegistry;
    private final String environment;
    private final boolean tracingAgentEnabled;
    private final String otlpProtocol;
    private final String samplingStrategy;
    private final ObservabilityLiveHealthProbeService liveHealthProbeService;

    public ObservabilityService(
            WorkflowRepository workflowRepository,
            ExecutionEventRepository executionEventRepository,
            MeterRegistry meterRegistry,
            String environment,
            boolean tracingAgentEnabled,
            String otlpProtocol,
            String samplingStrategy
    ) {
        this(
                workflowRepository,
                executionEventRepository,
                meterRegistry,
                environment,
                tracingAgentEnabled,
                otlpProtocol,
                samplingStrategy,
                null
        );
    }

    @Autowired
    public ObservabilityService(
            WorkflowRepository workflowRepository,
            ExecutionEventRepository executionEventRepository,
            @Autowired(required = false) MeterRegistry meterRegistry,
            @Value("${orynx.observability.environment:local}") String environment,
            @Value("${OTEL_JAVAAGENT_ENABLED:false}") boolean tracingAgentEnabled,
            @Value("${OTEL_EXPORTER_OTLP_PROTOCOL:grpc}") String otlpProtocol,
            @Value("${OTEL_TRACES_SAMPLER:parentbased_traceidratio}") String samplingStrategy,
            @Autowired(required = false) ObservabilityLiveHealthProbeService liveHealthProbeService
    ) {
        this.workflowRepository = workflowRepository;
        this.executionEventRepository = executionEventRepository;
        this.meterRegistry = meterRegistry;
        this.environment = environment;
        this.tracingAgentEnabled = tracingAgentEnabled;
        this.otlpProtocol = otlpProtocol;
        this.samplingStrategy = samplingStrategy;
        this.liveHealthProbeService = liveHealthProbeService;
    }

    @Transactional(readOnly = true)
    public ObservabilityOverviewResponse getOverview() {
        Long userId = requireAuthenticatedUserId();
        long startNanos = System.nanoTime();
        try {
            long totalWorkflows = workflowRepository.countByUserId(userId);
            long runningWorkflows = workflowRepository.countByUserIdAndStatus(userId, WorkflowStatus.RUNNING);
            long completedWorkflows = workflowRepository.countByUserIdAndStatus(userId, WorkflowStatus.COMPLETED);
            long failedWorkflows = workflowRepository.countByUserIdAndStatus(userId, WorkflowStatus.FAILED);
            long totalEvents = executionEventRepository.countByWorkflowUserId(userId);
            long tracedEvents = executionEventRepository.countTracedByWorkflowUserId(userId);
            long failureEvents = executionEventRepository.countFailuresByWorkflowUserId(userId);

            Map<String, ObservabilityLiveHealthProbeService.ProbeResult> liveResults =
                    (liveHealthProbeService != null && liveHealthProbeService.isEnabled())
                            ? liveHealthProbeService.probeReachableServices()
                            : Map.of();

            List<ObservabilityOverviewResponse.ServiceObservabilityStatus> services = List.of(
                    buildServiceStatus("gateway-service", "API Edge, Rate Limit & JWT Verification", liveResults),
                    buildServiceStatus("auth-service", "RS256 Identity, JWKS & Revocation", liveResults),
                    buildServiceStatus("orchestrator-service", "Workflow Control Plane, DAG & Timeline", liveResults),
                    buildServiceStatus("planning-service", "AI Workflow Plan Generation", liveResults),
                    buildServiceStatus("execution-service", "Distributed Task Execution & Leases", liveResults),
                    buildServiceStatus("memory-service", "Durable Organizational Memory & Execution Snapshots", liveResults),
                    buildServiceStatus("realtime-service", "Kafka-to-WebSocket/STOMP Realtime Fan-Out", liveResults)
            );

            return ObservabilityOverviewResponse.builder()
                    .environment(environment)
                    .tracingAgentEnabled(tracingAgentEnabled)
                    .otlpProtocol(otlpProtocol)
                    .samplingStrategy(samplingStrategy)
                    .totalWorkflows(totalWorkflows)
                    .runningWorkflows(runningWorkflows)
                    .completedWorkflows(completedWorkflows)
                    .failedWorkflows(failedWorkflows)
                    .totalEvents(totalEvents)
                    .tracedEvents(tracedEvents)
                    .failureEvents(failureEvents)
                    .services(services)
                    .build();
        } finally {
            recordTimer("orynx.observability.overview.latency", startNanos);
        }
    }

    @Transactional(readOnly = true)
    public TraceCorrelationResponse getTraceCorrelation(String rawTraceId) {
        Long userId = requireAuthenticatedUserId();
        String traceId = TraceContextSupport.normalizeTraceId(rawTraceId);
        if (traceId == null) {
            throw new IllegalArgumentException("traceId must be a valid non-zero 32-character hex W3C trace ID");
        }

        long startNanos = System.nanoTime();
        try {
            final int maxCorrelatedEvents = 500;
            List<ExecutionEvent> rawEvents = executionEventRepository
                    .findByTraceIdAndUserIdOrderByTimestampAscIdAsc(
                            traceId,
                            userId,
                            PageRequest.of(0, maxCorrelatedEvents + 1)
                    );
            boolean truncated = rawEvents.size() > maxCorrelatedEvents;
            List<ExecutionEvent> events = truncated
                    ? rawEvents.subList(0, maxCorrelatedEvents)
                    : rawEvents;

            List<ExecutionTimelineResponse> mapped = events.stream()
                    .map(ExecutionTimelineService::toResponse)
                    .toList();

            List<Long> workflowIds = events.stream()
                    .map(ExecutionEvent::getWorkflowId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();

            List<Long> executionIds = events.stream()
                    .map(ExecutionEvent::getExecutionId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();

            List<Long> taskIds = events.stream()
                    .map(ExecutionEvent::getTaskId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();

            List<String> servicesInvolved = events.stream()
                    .map(ExecutionEvent::getSourceService)
                    .filter(s -> s != null && !s.isBlank())
                    .distinct()
                    .toList();

            int errorCount = (int) events.stream()
                    .filter(e -> "FAILURE".equalsIgnoreCase(e.getOutcome()) || e.getErrorCode() != null)
                    .count();

            Long startTs = events.isEmpty() ? null : events.get(0).getTimestamp();
            Long endTs = events.isEmpty() ? null : events.get(events.size() - 1).getTimestamp();
            Long durationMs = (startTs != null && endTs != null && endTs >= startTs) ? (endTs - startTs) : null;

            return TraceCorrelationResponse.builder()
                    .traceId(traceId)
                    .workflowIds(workflowIds)
                    .executionIds(executionIds)
                    .taskIds(taskIds)
                    .servicesInvolved(servicesInvolved)
                    .eventCount(mapped.size())
                    .truncated(truncated)
                    .errorCount(errorCount)
                    .startTimestamp(startTs)
                    .endTimestamp(endTs)
                    .durationMs(durationMs)
                    .correlatedEvents(mapped)
                    .build();
        } finally {
            recordTimer("orynx.observability.trace.lookup.latency", startNanos);
        }
    }

    private ObservabilityOverviewResponse.ServiceObservabilityStatus buildServiceStatus(
            String name,
            String role,
            Map<String, ObservabilityLiveHealthProbeService.ProbeResult> liveResults
    ) {
        ObservabilityLiveHealthProbeService.ProbeResult liveResult = liveResults.get(name);
        if (liveResult != null) {
            return ObservabilityOverviewResponse.ServiceObservabilityStatus.builder()
                    .name(name)
                    .role(role)
                    .telemetryStatus(liveResult.telemetryStatus())
                    .statusSource(liveResult.statusSource())
                    .liveHealthChecked(liveResult.liveHealthChecked())
                    .build();
        }
        return ObservabilityOverviewResponse.ServiceObservabilityStatus.builder()
                .name(name)
                .role(role)
                .telemetryStatus("INSTRUMENTED")
                .statusSource("STATIC_INVENTORY")
                .liveHealthChecked(false)
                .build();
    }

    private Long requireAuthenticatedUserId() {
        Long userId = UserContext.getUserId();
        if (userId == null) {
            throw new UnauthorizedException("Authentication required for observability access");
        }
        return userId;
    }

    private void recordTimer(String name, long startNanos) {
        if (meterRegistry != null) {
            Timer.builder(name)
                    .register(meterRegistry)
                    .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        }
    }
}
