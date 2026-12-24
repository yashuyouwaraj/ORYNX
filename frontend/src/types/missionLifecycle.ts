export type MissionLifecycleState =
  | "DRAFT"
  | "PLANNED"
  | "AWAITING_APPROVAL"
  | "APPROVED"
  | "PROVISIONING"
  | "READY"
  | "RUNNING"
  | "PAUSED"
  | "BLOCKED"
  | "COMPLETED"
  | "FAILED"
  | "CANCELLED"
  | "EXPIRED";

export interface MissionStateResponse {
  missionId: string;
  workflowId: number | null;
  ownerUserId: number;
  state: MissionLifecycleState;
  currentPlanVersion: number;
  executingPlanVersion: number | null;
  generation: number;
  allowedTransitions: MissionLifecycleState[];
  lastReason: string;
  updatedAt: number;
}

export interface PlanVersionSnapshot {
  version: number;
  missionId: string;
  workflowId: number | null;
  planHash: string;
  reason: string;
  createdByUserId: number;
  createdAt: number;
  approved: boolean;
  approvedByUserId: number | null;
  approvedAt: number | null;
  rolledBack: boolean;
  sourceVersion: number | null;
}

export interface MissionAuditEntry {
  eventId: string;
  tenantId: number;
  missionId: string;
  workflowId: number | null;
  planVersion: number;
  actor: string;
  eventType: string;
  fromState: string | null;
  toState: string | null;
  reason: string;
  timestamp: number;
  correlationId: string | null;
}
