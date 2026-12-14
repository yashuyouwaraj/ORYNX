export type DesignerTaskType =
  | "HTTP_CALL"
  | "HUMAN_WAIT"
  | "TRANSFORM"
  | "ECHO"
  | "SIMULATED"
  | "NOOP";

export type JoinPolicy = "ALL_SUCCESS" | "ANY_SUCCESS";

export type TaskPriority = "LOW" | "NORMAL" | "HIGH" | "CRITICAL";

export type WorkflowTriggerMode = "MANUAL" | "SCHEDULE" | "WEBHOOK" | "FORM";

export type HttpMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

export interface RetryPolicySpec {
  initialBackoffMs?: number;
  maxBackoffMs?: number;
  backoffMultiplier?: number;
  jitter?: boolean;
}

export interface DesignerNodeConfig {
  // HTTP_CALL fields
  method?: HttpMethod;
  url?: string;
  headersJson?: string;
  bodyText?: string;
  // HUMAN_WAIT fields
  waitType?: "APPROVAL" | "SIGNAL";
  prompt?: string;
  expectedSignalName?: string;
  timeoutSeconds?: string;
  // Generic JSON config for TRANSFORM / ECHO / SIMULATED / NOOP
  rawConfigJson?: string;
  // Optional Capability Registry binding metadata
  capabilityKey?: string;
  capabilityVersion?: string;
}

export interface DesignerNode {
  id: string;
  taskKey: string;
  name: string;
  taskType: DesignerTaskType;
  position: { x: number; y: number };
  joinPolicy: JoinPolicy;
  priority?: TaskPriority;
  timeoutMs: number;
  maxRetries: number;
  retryPolicy: RetryPolicySpec;
  config: DesignerNodeConfig;
  whenJson: string;
  agentKey?: string;
}

export interface DesignerEdge {
  id: string;
  source: string; // source node id (dependency)
  target: string; // target node id (dependent)
}

export interface DesignerDraft {
  name: string;
  goal: string;
  dependsOnWorkflowId?: number | null;
  autoTriggerOnDependency?: boolean | null;
  nodes: DesignerNode[];
  edges: DesignerEdge[];
}

export type ValidationSeverity = "error" | "warning" | "info";

export interface ValidationIssue {
  id: string;
  severity: ValidationSeverity;
  code: string;
  message: string;
  nodeId?: string;
  edgeId?: string;
}

export interface ValidationReport {
  valid: boolean;
  errorCount: number;
  warningCount: number;
  infoCount: number;
  maxDepth: number;
  issues: ValidationIssue[];
}

export interface CreateWorkflowTaskPayload {
  taskKey: string;
  name: string;
  taskType: DesignerTaskType;
  dependsOn: string[];
  config?: Record<string, unknown>;
  when?: Record<string, unknown>;
  joinPolicy: JoinPolicy;
  priority?: TaskPriority;
  timeoutMs: number;
  maxRetries: number;
  retryPolicy?: RetryPolicySpec;
  agentKey?: string;
}

export interface CreateWorkflowPayload {
  name: string;
  goal: string;
  scheduledAt?: string;
  dependsOnWorkflowId?: number;
  tasks: CreateWorkflowTaskPayload[];
}

export interface TaskTypeCatalogItem {
  type: DesignerTaskType;
  label: string;
  category: "Integration" | "Data" | "Control & Testing";
  description: string;
}

export const TASK_TYPE_CATALOG: TaskTypeCatalogItem[] = [
  {
    type: "HTTP_CALL",
    label: "HTTP Call",
    category: "Integration",
    description: "Invoke an external HTTP/REST endpoint with SSRF protection and {{secret:...}} refs.",
  },
  {
    type: "HUMAN_WAIT",
    label: "Human Wait",
    category: "Control & Testing",
    description: "Pause execution for human approval or external signal and pass payload downstream.",
  },
  {
    type: "TRANSFORM",
    label: "Transform",
    category: "Data",
    description: "Map or transform upstream task outputs using {{tasks.<key>.output...}} expressions.",
  },
  {
    type: "ECHO",
    label: "Echo",
    category: "Data",
    description: "Emit or pass through structured payload values for downstream tasks.",
  },
  {
    type: "SIMULATED",
    label: "Simulated",
    category: "Control & Testing",
    description: "Simulated task execution for resilience testing and latency/failure drills.",
  },
  {
    type: "NOOP",
    label: "No-Op",
    category: "Control & Testing",
    description: "Lightweight structural anchor, fan-in join gate, or start/terminal milestone.",
  },
];
