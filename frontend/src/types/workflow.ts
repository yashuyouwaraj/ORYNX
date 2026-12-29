export interface Workflow {
  id: number;
  name: string;
  goal: string;
  status: string;
  scheduledAt?: string | null;
  scheduled?: boolean;
  startedAt?: number | null;
  completedAt?: number | null;
  userId?: number | null;
  orgRefId?: number | null;
  currentVersion?: number;
  currentVersionId?: number | null;
  dependsOnWorkflow?: { id: number; name?: string } | null;
  autoTriggerOnDependency?: boolean | null;
}

export interface WorkflowEvent {
  workflowId: number;
  executionId?: number;
  workflowName: string;
  goal?: string;
  status: string;
  generation?: number;
  timestamp?: number;
  eventId?: string;
}

export interface WorkflowExecution {
  id: number;
  workflowId?: number | null;
  status: string;
  startedAt?: number | null;
  completedAt?: number | null;
  durationMs?: number | null;
  executionGeneration?: number | null;
  versionId?: number | null;
  versionNumber?: number | null;
  inputJson?: string | null;
  outputJson?: string | null;
  parentExecutionId?: number | null;
  parentWorkflowId?: number | null;
  triggerSource?: string | null;
  chainDepth?: number | null;
  idempotencyKey?: string | null;
}

export type TaskPriority = "LOW" | "NORMAL" | "HIGH" | "CRITICAL";

export interface WorkflowVersionTaskSpec {
  taskKey: string;
  name: string;
  taskType:
    | "HTTP_CALL"
    | "GOOGLE_CONNECTOR"
    | "HUMAN_WAIT"
    | "TRANSFORM"
    | "ECHO"
    | "SIMULATED"
    | "NOOP"
    | "IF_ELSE"
    | "SWITCH"
    | "MERGE"
    | "LOOP"
    | "WAIT"
    | "CALL_WORKFLOW"
    | "DATA_MAP"
    | "CSV_PARSE"
    | "HTML_EXTRACT";
  dependsOn?: string[] | null;
  config?: Record<string, unknown> | null;
  when?: Record<string, unknown> | null;
  joinPolicy?: "ALL_SUCCESS" | "ANY_SUCCESS" | null;
  priority?: TaskPriority | null;
  timeoutMs?: number | null;
  executionOrder?: number | null;
  maxRetries?: number | null;
  agentKey?: string | null;
  retryPolicy?: {
    initialBackoffMs?: number;
    maxBackoffMs?: number;
    backoffMultiplier?: number;
    jitter?: boolean;
  } | null;
}

export interface WorkflowVersionDefinition {
  name: string;
  goal: string;
  scheduledAt?: string | null;
  dependsOnWorkflowId?: number | null;
  autoTriggerOnDependency?: boolean | null;
  tasks: WorkflowVersionTaskSpec[];
}

export interface WorkflowVersionSummary {
  id: number;
  workflowId: number;
  versionNumber: number;
  name: string;
  goal: string;
  taskCount: number;
  createdAt: number;
  createdByUserId?: number | null;
  current: boolean;
}

export interface WorkflowVersionDetail {
  id: number;
  workflowId: number;
  versionNumber: number;
  name: string;
  goal: string;
  createdAt: number;
  createdByUserId?: number | null;
  current: boolean;
  definition: WorkflowVersionDefinition;
}

export interface WorkflowExecutionAnalytics {
  workflowId: number;
  workflowName: string;
  totalExecutions: number;
  successfulExecutions: number;
  failedExecutions: number;
  successRate: number;
  averageDurationMs: number;
  fastestExecutionMs: number;
  slowestExecutionMs: number;
}

export type WorkflowLifecycleAction =
  | "start"
  | "pause"
  | "resume"
  | "cancel"
  | "retry";

export interface DashboardSummary {
  totalWorkflows: number;
  runningWorkflows: number;
  pausedWorkflows: number;
  completedWorkflows: number;
  failedWorkflows: number;
  createdWorkflows: number;
  cancelledWorkflows: number;
}

export interface PlatformHealth {
  gateway?: string;
  orchestrator?: string;
  planning?: string;
}

export type ScheduleType = "CRON";

export type ScheduleVersionPolicy =
  | "PINNED_VERSION"
  | "CURRENT_VERSION_AT_FIRE_TIME";

export type MissedFirePolicy = "SKIP" | "CATCH_UP_ONCE" | "CATCH_UP_ALL";

export type ScheduleConcurrencyPolicy =
  | "ALLOW"
  | "FORBID_OVERLAPPING"
  | "SKIP_IF_RUNNING";

export type ScheduleDispatchStatus =
  | "CLAIMED"
  | "DISPATCHED"
  | "SKIPPED_CONCURRENCY"
  | "SKIPPED_MISSED"
  | "FAILED";

export type ScheduleLifecycleAction = "pause" | "resume" | "enable" | "disable";

export interface WorkflowSchedule {
  id: number;
  workflowId: number;
  workflowName: string;
  name: string;
  scheduleType: ScheduleType;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  paused: boolean;
  nextFireAt: number | null;
  lastFireAt: number | null;
  versionPolicy: ScheduleVersionPolicy;
  pinnedVersionNumber: number | null;
  missedFirePolicy: MissedFirePolicy;
  concurrencyPolicy: ScheduleConcurrencyPolicy;
  scheduleGeneration: number;
  version: number;
  createdAt: number;
  updatedAt: number;
}

export interface ScheduleExecution {
  id: number;
  scheduleId: number;
  workflowId: number;
  executionId: number | null;
  resolvedVersionId: number | null;
  resolvedVersionNumber: number | null;
  scheduledFireAt: number;
  actualDispatchAt: number | null;
  schedulerLatenessMs: number | null;
  dispatchStatus: ScheduleDispatchStatus;
  missedFireHandled: boolean;
  failureReason: string | null;
  scheduleGeneration: number;
  createdAt: number;
}

export interface NextFirePreview {
  scheduleId: number | null;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  paused: boolean;
  nextFireAt: number | null;
  upcomingFireTimes: number[];
}

export interface CreateSchedulePayload {
  workflowId: number;
  name: string;
  cronExpression: string;
  timezone: string;
  enabled?: boolean;
  versionPolicy?: ScheduleVersionPolicy;
  pinnedVersionNumber?: number | null;
  missedFirePolicy?: MissedFirePolicy;
  concurrencyPolicy?: ScheduleConcurrencyPolicy;
}

export interface UpdateSchedulePayload {
  name: string;
  cronExpression: string;
  timezone: string;
  versionPolicy: ScheduleVersionPolicy;
  pinnedVersionNumber?: number | null;
  missedFirePolicy: MissedFirePolicy;
  concurrencyPolicy: ScheduleConcurrencyPolicy;
  expectedVersion: number;
}
