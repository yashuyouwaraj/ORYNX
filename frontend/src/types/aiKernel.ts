export type RoutingPolicy =
  | "FAST"
  | "BALANCED"
  | "REASONING"
  | "CODE"
  | "LONG_CONTEXT"
  | "FALLBACK";

export type ModelProviderStatus =
  | "AVAILABLE"
  | "DEGRADED"
  | "UNAVAILABLE"
  | "UNCONFIGURED";

export type KernelDecisionStage =
  | "MODEL_REASONING"
  | "VALIDATED_DECISION"
  | "PROPOSED_ACTION"
  | "APPROVED_ACTION"
  | "EXECUTED_ACTION";

export interface ModelSelectionDecision {
  resolvedPolicy: RoutingPolicy;
  provider: string;
  selectedModelId: string;
  fallbackModelId: string | null;
  providerStatus: ModelProviderStatus;
  liveProviderConfigured: boolean;
  fallbackSelected: boolean;
  reason: string;
}

export interface KernelDecisionResponse {
  decisionId: string;
  missionId: string | null;
  redactedIntent: string;
  classification: string;
  riskLevel: string;
  stage: KernelDecisionStage;
  routingDecision: ModelSelectionDecision;
  requiresHumanApproval: boolean;
  authorizesSensitiveOperations: boolean;
  contextBytes: number;
  secretsRedacted: boolean;
  correlationId: string | null;
  timestamp: number;
}
