export type CapabilityStatus = "ACTIVE" | "DEPRECATED";

export interface Capability {
  id: number;
  capabilityKey: string;
  version: string;
  displayName: string;
  description?: string | null;
  category: string;
  executionType: string;
  inputSchemaJson?: string | null;
  outputSchemaJson?: string | null;
  metadataJson?: string | null;
  status: CapabilityStatus;
  deprecatedReason?: string | null;
  deprecatedAt?: number | null;
  createdByUserId?: number | null;
  createdAt: number;
  updatedAt: number;
}

export interface RegisterCapabilityPayload {
  capabilityKey: string;
  version: string;
  displayName: string;
  description?: string;
  category: string;
  executionType: string;
  inputSchemaJson?: string;
  outputSchemaJson?: string;
  metadataJson?: string;
}

export interface DeprecateCapabilityPayload {
  reason: string;
}

export interface CapabilityListQuery {
  status?: CapabilityStatus;
  category?: string;
  q?: string;
  page?: number;
  size?: number;
}
