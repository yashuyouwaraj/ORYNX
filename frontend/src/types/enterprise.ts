export type OrgStatus = "ACTIVE" | "SUSPENDED";
export type MembershipStatus = "ACTIVE" | "INVITED" | "REVOKED";

export type EnterpriseRole =
  | "PLATFORM_ADMIN"
  | "ORGANIZATION_OWNER"
  | "ORGANIZATION_ADMIN"
  | "WORKSPACE_ADMIN"
  | "SECURITY_ADMIN"
  | "BILLING_ADMIN"
  | "MISSION_MANAGER"
  | "AGENT_OPERATOR"
  | "APPROVER"
  | "AUDITOR"
  | "MEMBER"
  | "VIEWER";

export interface EnterpriseOrg {
  orgKey: string;
  displayName: string;
  ownerUserId: number;
  status: OrgStatus;
  updatedAt: number;
}

export interface MyEnterpriseOrg {
  orgRefId: number;
  orgKey: string;
  displayName: string;
  status: OrgStatus;
  role: EnterpriseRole;
  updatedAt: number;
}

export interface EnterprisePolicy {
  orgKey: string;
  allowedProviders: string[];
  allowedModels: string[];
  maxContextTokens: number;
  dailyTokenBudget: number;
  requireApprovalExternalComms: boolean;
  requireApprovalProdDeploy: boolean;
  httpAllowedDomains?: string[];
  httpBlockedDomains?: string[];
  httpAllowedPorts?: number[];
  httpAllowedMethods?: string[];
  httpRequireApprovalMutating?: boolean;
  httpApprovalExemptDomains?: string[];
  policyVersion?: number;
  updatedAt: number;
}

export interface EnterpriseUsageSummary {
  orgKey: string;
  totalRecords: number;
  failedRecords: number;
  totalPromptTokens: number;
  totalCompletionTokens: number;
  estimatedCostUsd: number;
  costIsEstimatedOnly: boolean;
}

export interface EnterpriseAuditEvent {
  id: number;
  orgKey: string;
  userId: number;
  actorRole: string | null;
  action: string;
  resourceType: string;
  resourceId: string | null;
  outcome: string;
  policyDecision: string | null;
  correlationId: string | null;
  createdAt: number;
}
