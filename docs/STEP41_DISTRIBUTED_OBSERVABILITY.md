# OrynX Step 41 — Distributed Observability & Trace Correlation

**Branch:** `feat/step41-distributed-observability`  
**Base:** `feature/workflow-monitoring` (`eb9b9266d87c66bb30fd31049476bd86c26fbfc7`)

---

## 1. Architecture Overview & Retired `observability-service` Placeholder

OrynX uses an **in-process OpenTelemetry + Prometheus/Actuator + OTLP Collector + Tempo/Loki/Grafana** architecture rather than activating `services/observability-service`:
- All 7 active services (`gateway-service`, `auth-service`, `orchestrator-service`, `planning-service`, `execution-service`, `memory-service`, `realtime-service`) bundle `opentelemetry-javaagent-2.11.0.jar` in their container images and export OTLP telemetry to `otel-collector` (`4317`/`4318`) with bounded queues and timeouts.
- `otel-collector` redacts sensitive headers/tokens/secrets and routes traces to **Tempo** and logs to **Loki**, while **Prometheus** scrapes Actuator/Micrometer metrics and **Grafana** correlates metrics, traces, and logs.
- `services/observability-service` is **retired as a placeholder** (not an active or planned deployable service): `monitoring/` and in-process OpenTelemetry/Micrometer/Actuator handle telemetry collection, storage, alerting, and dashboards, while `orchestrator-service` owns the user-scoped observability API (`/api/v1/observability/**`) and tenant-scoped trace correlation over `execution_events`.

```mermaid
flowchart LR
    FE["Next.js Frontend<br/>/observability + W3C traceparent"] --> GW["gateway-service<br/>CorrelationIdFilter + X-Trace-Id"]
    GW --> AUTH["auth-service<br/>RequestCorrelationFilter"]
    GW --> ORCH["orchestrator-service<br/>RequestLoggingFilter + AsyncConfig<br/>ObservabilityController + V4 execution_events"]
    ORCH -->|WebClient + traceparent| PLAN["planning-service<br/>RequestLoggingFilter"]
    ORCH -->|Kafka + traceparent| EXEC["execution-service<br/>RequestCorrelationFilter + KafkaTracePropagator"]
    GW -.->|OTLP gRPC| OTEL["otel-collector"]
    AUTH -.->|OTLP gRPC| OTEL
    ORCH -.->|OTLP gRPC| OTEL
    PLAN -.->|OTLP gRPC| OTEL
    EXEC -.->|OTLP gRPC| OTEL
    OTEL --> TEMPO["Tempo (Traces)"]
    OTEL --> LOKI["Loki (Logs)"]
    TEMPO --> GRAF["Grafana"]
    LOKI --> GRAF
    PROM["Prometheus"] --> GRAF
```

---

## 2. Distributed Tracing & Context Propagation

### HTTP & W3C Trace Context (`traceparent`)
- `TraceContextSupport` (`orchestrator-service`) parses and validates W3C `traceparent` (`00-<32-hex-traceId>-<16-hex-spanId>-<flags>`), rejecting `ff` versions and all-zero `traceId`/`spanId`.
- Servlet/WebFlux filters across HTTP backend services (`CorrelationIdFilter`, `RequestLoggingFilter`, `RequestCorrelationFilter`) resolve `trace_id` and `span_id` from `Span.current()` when valid or from validated incoming `traceparent`, populate MDC for structured logging, emit `X-Trace-Id` on responses, and clean up MDC in `finally`.
- `PlanningClient` (`orchestrator-service`) injects `traceparent`, `X-Request-ID`, and `X-Correlation-ID` on outgoing `WebClient` requests to `planning-service`.

### Async & Kafka Propagation
- `AsyncConfig.observabilityTaskDecorator()` captures both OpenTelemetry `Context.current()` and `MDC.getCopyOfContextMap()` before dispatching to `workflowExecutor`, installs them on the worker thread, and restores/clears MDC in `finally`.
- Kafka trace propagation continues via `KafkaTraceContextPropagator` (`orchestrator-service`) and `ExecutionKafkaTracePropagator` (`execution-service`).

---

## 3. Workflow Event-History Trace Correlation

- **Flyway Migration (`V4__add_trace_correlation_to_execution_events.sql`)**: Additively adds `trace_id VARCHAR(32)`, `span_id VARCHAR(16)`, and partial index `idx_execution_events_trace_id`.
- **`WorkflowEventRecorder`**: Resolves `traceId`/`spanId` from `RecordRequest`, active OpenTelemetry `Span`, or validated MDC, and persists them in both JPA and PostgreSQL `ON CONFLICT DO NOTHING` paths.
- **User-Scoped Observability API (`ObservabilityController` / `ObservabilityService`)**:
  - `GET /api/v1/observability/overview` — returns authenticated user-scoped workflow/traced-event counts and service telemetry status.
  - `GET /api/v1/observability/traces/{traceId}` — validates 32-hex W3C `traceId` and queries `ExecutionEventRepository.findByTraceIdAndUserIdOrderByTimestampAscIdAsc(traceId, userId)` so cross-user `traceId` lookups never expose another tenant's events.
  - Routed via `gateway-service` (`routes[15]: /api/v1/observability/**`).

---

## 4. Frontend Observability & Grafana

- **Frontend (`/observability`)**:
  - `ObservabilityConsole.tsx` + `src/app/observability/page.tsx` provide Platform & Telemetry Overview, 7-service status table, W3C `traceId` search, correlated workflow/execution/task event timeline, and optional Grafana Tempo deep-links (`NEXT_PUBLIC_GRAFANA_URL`).
  - `WorkflowTimeline.tsx` links events with `traceId` directly to `/observability?traceId=...`.
- **Grafana (`monitoring/grafana/dashboards/orynx-trace-correlation.json`)**:
  - Provisioned dashboard tracking `orynx_workflows_started_total`, `orynx_workflows_completed_total`, `orynx_workflows_retried_total`, `orynx_workflows_duration_seconds_*`, and cross-service `http_server_requests_seconds_*` latency/5xx rates, validated by `DistributedObservabilityTest`.

---

## 5. Security, Sampling & Known Limitations

- **Security**: No JWTs, passwords, or raw payloads are placed in trace attributes or logs (`ObservabilitySanitizer`, `otel-collector` `attributes/redact_traces` + `transform/redact_logs`). Trace lookup is strictly user-scoped (`w.userId = :userId`).
- **Sampling & Resilience**: Services use `parentbased_traceidratio` (`OTEL_TRACES_SAMPLER_ARG`, default `1.0` in dev) with bounded batch queues (`2048`) and export timeouts (`5000ms`), so telemetry outages never block workflow execution.
- **Known Limitations**: Full 10-container live Docker Compose + live browser UI verification was not executed in Prompt 1; verification relies on PostgreSQL 17 Testcontainers, unit/service suites, Next.js build, and Compose/env/DR validation.
