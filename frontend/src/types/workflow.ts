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
