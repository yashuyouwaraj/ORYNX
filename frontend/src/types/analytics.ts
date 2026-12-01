export interface Analytics {
  totalWorkflows: number;
  completedWorkflows: number;
  runningWorkflows: number;
  totalTasks: number;
  averageExecutionTime: number;
  workflowSuccessRate: number;
  workflowFailureRate: number;
  executedTaskCount: number;
  eventCount: number;
}

export type GlobalWorkflowAnalytics = Analytics;

export interface WorkflowPerformanceItem {
  workflowName: string;
  durationMs: number;
}

export interface WorkflowPerformanceSummary {
  fastestWorkflow?: string | null;
  fastestDuration?: number | null;
  slowestWorkflow?: string | null;
  slowestDuration?: number | null;
  averageDuration?: number | null;
  completedWorkflowCount?: number | null;
}

export interface WorkflowHealthItem {
  workflowName: string;
  durationMs: number;
  health: "HEALTHY" | "WARNING" | "CRITICAL" | string;
  reason: string;
}

export type AnalyticsTimeRange = "24h" | "7d" | "30d" | "90d" | "ALL";

export type AnalyticsStatusFilter =
  | "ALL"
  | "COMPLETED"
  | "FAILED"
  | "RUNNING"
  | "PAUSED"
  | "CREATED"
  | "CANCELLED";

export interface ExecutionTrendBucket {
  label: string;
  total: number;
  completed: number;
  failed: number;
  other: number;
}

export interface OperationalInsight {
  id: string;
  severity: "info" | "warning" | "critical";
  title: string;
  detail: string;
  workflowId?: number;
}
