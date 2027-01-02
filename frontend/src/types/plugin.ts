export interface PluginCatalogItem {
  pluginKey: string;
  version: string;
  orgRefId: number | null;
  displayName: string;
  description: string | null;
  visibility: "PUBLIC" | "ORG_PRIVATE" | string;
  trustTier: "VERIFIED" | "ORG_PRIVATE" | "UNTRUSTED" | string;
  requiredRuntimeType: string | null;
  permissions: string[];
  capabilities: string[];
  manifestSha256: string;
  status: string;
  installationStatus: string | null;
  externalActionsAuthorized: boolean;
  createdAt: number;
  updatedAt: number;
}

export interface CapabilityCompatibilityEntry {
  capabilityKey: string;
  skillKey: string;
  toolKey: string;
  requiredRuntimeCapability: string;
  matchedRuntimeId: string | null;
  matchedRuntimeType: string | null;
  runtimeStatus: string;
  available: boolean;
  riskLevel: string;
}

export interface CapabilityResolutionResult {
  resolved: boolean;
  capabilityKey: string | null;
  skillKey: string | null;
  toolKey: string | null;
  runtimeId: string | null;
  runtimeType: string | null;
  runtimeStatus: string | null;
  isolationVerified: boolean;
  requiresHitl: boolean;
  chain: string[];
  failureReason: string | null;
}
