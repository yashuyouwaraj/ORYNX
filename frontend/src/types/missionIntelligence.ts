export type RecommendationAction =
  | "CONTINUE"
  | "RETRY"
  | "REASSIGN"
  | "DELEGATE"
  | "REVISE_PLAN"
  | "REQUEST_APPROVAL"
  | "ESCALATE_HUMAN"
  | "COMPLETE";

export interface MissionIntelligenceContext {
  missionId: string;
  workflowId: number | null;
  objective: string;
  expectedOutcome: string;
  planVersion: number;
  planHash: string;
  missionState: string;
  executionState: string;
  completedTasks: string[];
  runningTasks: string[];
  blockedTasks: string[];
  failedTasks: string[];
  pendingApprovals: string[];
  validatedFindings: string[];
  risksAndConstraints: string[];
  secretsRedacted: boolean;
  contextBytes: number;
}

export interface IntelligenceRecommendation {
  id: string;
  action: RecommendationAction;
  reason: string;
  evidenceRefs: string[];
  affectedTaskKeys: string[];
  affectedAgentKeys: string[];
  riskLevel: string;
  expectedImpact: string;
  requiredPermissions: string[];
  requiresHumanIntervention: boolean;
  requiresApproval: boolean;
}

export interface MissionIntelligenceAssessResponse {
  context: MissionIntelligenceContext;
  healthStatus: string;
  recommendations: IntelligenceRecommendation[];
  planRevisionRecommended: boolean;
  authorizesSensitiveOperations: boolean;
  stage: string;
  evaluatedAt: number;
}

export interface ProposedAdaptivePlanResponse {
  proposalId: string;
  missionId: string;
  basePlanVersion: number;
  basePlanHash: string;
  validationPassed: boolean;
  validationErrors: string[];
  plannerSource: string;
  requiresApproval: boolean;
  stage: string;
  createdAt: number;
}
