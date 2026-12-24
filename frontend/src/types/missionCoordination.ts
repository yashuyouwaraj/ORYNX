import type { AgentRoleType, DepartmentType } from "./missionOrg";

export type DelegationMessageType =
  | "DELEGATE"
  | "ACCEPT"
  | "REJECT"
  | "CONTEXT_HANDOFF"
  | "RESULT_HANDOFF"
  | "CLARIFY"
  | "STATUS"
  | "ESCALATE"
  | "CANCEL";

export type ConflictSeverity = "LOW" | "MEDIUM" | "HIGH" | "CRITICAL";

export interface DelegationRecord {
  accepted: boolean;
  idempotencyKey: string;
  missionId: string;
  workflowId: number | null;
  executionId: number | null;
  parentTaskKey: string;
  delegatedTaskKey: string;
  senderAgentKey: string;
  recipientAgentKey: string;
  messageType: DelegationMessageType;
  delegationDepth: number;
  maxDelegationDepth: number;
  deadlineEpochMs: number;
  correlationId: string | null;
  reason: string;
  persistedToAgentMessages: boolean;
  timestamp: number;
}

export interface PeerReviewResult {
  approved: boolean;
  decision: string;
  taskKey: string;
  authorAgentKey: string;
  reviewerAgentKey: string;
  failedCriteria: string[];
  reworkRequested: boolean;
  reassignRecommended: boolean;
  escalateToHuman: boolean;
  recommendedReassignAgentKey: string | null;
  rationale: string;
}

export interface ConflictResolutionDecision {
  conflictId: string;
  missionId: string;
  taskKey: string | null;
  conflictType: string;
  severity: ConflictSeverity;
  resolutionRoute: string;
  requiresHumanEscalation: boolean;
  resolvedByLlm: boolean;
  rationale: string;
  evidenceKeysCompared: string[];
  timestamp: number;
}

export interface CoordinatorRecommendation {
  action: string;
  targetTaskKey: string | null;
  recommendedAgentKey: string | null;
  rationale: string;
  requiresGovernanceApproval: boolean;
}

export interface CoordinatorAssessment {
  missionId: string;
  overallStatus: string;
  blockedTasks: string[];
  failedTasks: string[];
  completedTasks: string[];
  agentWorkload: Record<string, number>;
  recommendations: CoordinatorRecommendation[];
  planRevisionRecommended: boolean;
  authorizesSensitiveOperations: boolean;
  evaluatedAt: number;
}

export interface AgentSummaryItem {
  agentKey: string;
  role: AgentRoleType;
  department: DepartmentType;
  status: string;
}
