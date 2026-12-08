import type { TimelineEvent } from "./timeline";

export interface ServiceObservabilityStatus {
  name: string;
  role: string;
  telemetryStatus: string;
  statusSource?: string;
  liveHealthChecked?: boolean;
}

export interface ObservabilityOverview {
  environment: string;
  tracingAgentEnabled: boolean;
  otlpProtocol: string;
  samplingStrategy: string;
  totalWorkflows: number;
  runningWorkflows: number;
  completedWorkflows: number;
  failedWorkflows: number;
  totalEvents: number;
  tracedEvents: number;
  failureEvents: number;
  services: ServiceObservabilityStatus[];
}

export interface TraceCorrelationResponse {
  traceId: string;
  workflowIds: number[];
  executionIds: number[];
  taskIds: number[];
  servicesInvolved: string[];
  eventCount: number;
  truncated?: boolean;
  errorCount: number;
  startTimestamp: number | null;
  endTimestamp: number | null;
  durationMs: number | null;
  correlatedEvents: TimelineEvent[];
}
