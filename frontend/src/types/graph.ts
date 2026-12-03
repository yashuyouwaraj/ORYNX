export interface GraphNode {
  id: number;
  label: string;
  status?: string;
  x: number;
  y: number;
  taskKey?: string;
  taskType?: string;
  retryCount?: number;
  depth?: number;
}

export interface GraphConnection {
  source: number;
  target: number;
}

export interface WorkflowTaskNode {
  id: number;
  taskKey?: string;
  name: string;
  taskType?: string;
  agentKey?: string | null;
  status?: string;
  executionOrder?: number;
  dependsOn?: string[];
  retryCount?: number;
  maxRetries?: number;
  configJson?: string | null;
  whenJson?: string | null;
  joinPolicy?: string | null;
  retryPolicyJson?: string | null;
  timeoutMs?: number | null;
  outputJson?: string | null;
  errorMessage?: string | null;
  startedAt?: number | null;
  completedAt?: number | null;
}
