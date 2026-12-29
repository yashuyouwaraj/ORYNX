export type DepartmentType =
  | "RESEARCH"
  | "STRATEGY"
  | "ENGINEERING"
  | "DATA_ANALYSIS"
  | "OPERATIONS"
  | "COMMUNICATIONS"
  | "QUALITY_ASSURANCE"
  | "SECURITY";

export type AgentRoleType =
  | "RESEARCHER"
  | "PLANNER"
  | "ANALYST"
  | "ENGINEER"
  | "EXECUTOR"
  | "REVIEWER"
  | "SECURITY"
  | "COORDINATOR";

export type ApprovalCategory =
  | "EXTERNAL_COMMUNICATION"
  | "GITHUB_MUTATION"
  | "MICROSOFT_FILE_MUTATION"
  | "FINANCIAL_OPERATION"
  | "PRODUCTION_DEPLOYMENT"
  | "DESTRUCTIVE_OPERATION";

export interface PlanMissionRequest {
  missionId?: string;
  goal: string;
  requiredConnectors?: string[];
  includeSecurityReview?: boolean;
  maxRetries?: number;
  useAiPlanner?: boolean;
}

export interface AgentDefinition {
  agentKey: string;
  role: AgentRoleType;
  department: DepartmentType;
  displayName: string;
  objective: string;
  responsibilities: string[];
  capabilityRequirements: string[];
  availableTools: string[];
  memoryScopeRef: string;
  status: string;
}

export interface MissionTaskNode {
  taskKey: string;
  name: string;
  department: DepartmentType;
  assignedAgentKey: string;
  dependsOn: string[];
  wave: number;
  requiresApproval: boolean;
  approvalCategory: ApprovalCategory | null;
  acceptanceCriteria: string[];
  maxRetries: number;
  escalateOnFailure: boolean;
  fallbackAgentKey: string | null;
}

export interface CommunicationEdge {
  fromAgentKey: string;
  toAgentKey: string;
  sourceTaskKey: string;
  targetTaskKey: string;
  messageType: string;
  maxHops: number;
}

export interface MissionOrganizationPlan {
  missionId: string;
  goal: string;
  complexity: "SIMPLE" | "STANDARD" | "COMPLEX";
  departments: DepartmentType[];
  agents: AgentDefinition[];
  tasks: MissionTaskNode[];
  communicationEdges: CommunicationEdge[];
  approvalCheckpoints: string[];
  completionCriteria: string[];
  parallelWaves: number;
  maxCommunicationHops: number;
  observability: Record<string, unknown>;
}

export interface ProvisionMissionOrgResponse {
  missionId: string;
  createdAgentKeys: string[];
  reusedAgentKeys: string[];
  memoryScopeKey: string;
  taskCount: number;
  approvalCheckpointCount: number;
}

export interface MaterializeMissionResponse {
  missionId: string;
  workflowId: number;
  workflowName: string;
  createdAgentKeys: string[];
  reusedAgentKeys: string[];
  memoryScopeKey: string;
  taskCount: number;
  approvalCheckpointCount: number;
  plannerSource: string;
  orgRefId?: number | null;
}
