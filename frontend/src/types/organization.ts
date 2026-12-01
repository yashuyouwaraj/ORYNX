export interface ApiEnvelope<T> {
  success: boolean;
  message: string;
  data: T;
}

export interface SecretMetadata {
  id: number;
  secretKey: string;
  keyVersion: number;
  createdAt: string;
  updatedAt: string;
}

export interface CreateSecretInput {
  secretKey: string;
  value: string;
}

export interface AuthRoleAudit {
  id: number;
  targetUserId: number;
  targetEmail: string;
  previousRole: string | null;
  newRole: string;
  initiatedBy: string;
  action: string;
  reason: string | null;
  createdAt: string;
}

export interface RoleUpdateInput {
  role: "USER" | "ADMIN";
  reason: string;
}

export interface TokenRevocationResult {
  userId: number;
  tokensValidAfter: string;
}

export interface SigningKeyMetadata {
  activeKid?: string;
  verificationKids?: string[];
  totalKeys?: number;
  [key: string]: unknown;
}

export interface TenantJwtClaims {
  subject: string | null;
  userId: number | null;
  role: string | null;
  issuer: string | null;
  audience: string | null;
  issuedAtMs: number | null;
  expiresAtMs: number | null;
  jti: string | null;
}

export type SecretSortKey = "updated_desc" | "key_asc" | "key_desc";
