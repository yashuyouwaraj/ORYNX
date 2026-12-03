export type AgentStatus = "ACTIVE" | "DISABLED";

export interface Agent {
  id: number;
  agentKey: string;
  displayName: string;
  role: string;
  status: AgentStatus;
  allowedCapabilities: string[];
  metadata?: Record<string, unknown> | null;
  createdAt: number;
  updatedAt: number;
}

export interface CreateAgentPayload {
  agentKey: string;
  displayName: string;
  role: string;
  allowedCapabilities?: string[];
  metadata?: Record<string, unknown>;
}

export interface UpdateAgentPayload {
  displayName?: string;
  role?: string;
  status?: AgentStatus;
  allowedCapabilities?: string[];
  metadata?: Record<string, unknown>;
}

export interface AgentListQuery {
  status?: AgentStatus;
  page?: number;
  size?: number;
}

export interface AgentMessage {
  id: number | null;
  workflowId: number;
  executionId: number;
  generation: number;
  fromAgentKey: string;
  toAgentKey: string;
  sourceTaskKey: string;
  targetTaskKey: string;
  messageType: string;
  payloadJson?: string | null;
  correlationId?: string | null;
  idempotencyKey: string;
  createdAt: number;
}
