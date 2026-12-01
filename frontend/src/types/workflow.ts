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
  currentVersion?: number;
  currentVersionId?: number | null;
  dependsOnWorkflow?: { id: number; name?: string } | null;
}

export interface WorkflowEvent {
  workflowId: number;
  workflowName: string;
  goal?: string;
  status: string;
  generation?: number;
  timestamp?: number;
  eventId?: string;
}

export interface WorkflowExecution {
  id: number;
  status: string;
  startedAt?: number | null;
  completedAt?: number | null;
  durationMs?: number | null;
  executionGeneration?: number | null;
  versionId?: number | null;
  versionNumber?: number | null;
}

export interface WorkflowVersionTaskSpec {
  taskKey: string;
  name: string;
  taskType: "HTTP_CALL" | "TRANSFORM" | "ECHO" | "SIMULATED" | "NOOP";
  dependsOn?: string[] | null;
  config?: Record<string, unknown> | null;
  when?: Record<string, unknown> | null;
  joinPolicy?: "ALL_SUCCESS" | "ANY_SUCCESS" | null;
  timeoutMs?: number | null;
  executionOrder?: number | null;
  maxRetries?: number | null;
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
