import type { AuthRoleAudit } from "@/types/organization";

export type BackendRoleName = "USER" | "ADMIN";

export interface BackendRoleDefinition {
  role: BackendRoleName;
  authority: string;
  summary: string;
  restrictions: string[];
}

export interface BackendCapabilityRow {
  id: string;
  area: string;
  endpointPattern: string;
  enforcement: string;
  userAccess: "Own resources (userId)" | "Denied (403)";
  adminAccess: "Own resources (userId)" | "Allowed (ADMIN)";
}

/**
 * Static roles enforced by OrynX auth-service, gateway-service, orchestrator-service,
 * and execution-service. Custom roles and granular permissions are not supported.
 */
export const BACKEND_ROLES: BackendRoleDefinition[] = [
  {
    role: "USER",
    authority: "ROLE_USER",
    summary:
      "Standard authenticated tenant principal. Can create and manage workflows, schedules, and secrets scoped strictly to its own userId.",
    restrictions: [
      "Cannot access /api/v1/admin/auth/**, /api/v1/users/admin, or outbox admin endpoints (403).",
      "Cannot view or mutate workflows, executions, or secrets owned by another userId.",
      "Cannot create custom roles or modify role assignments.",
    ],
  },
  {
    role: "ADMIN",
    authority: "ROLE_ADMIN",
    summary:
      "Platform operator role enforced via @PreAuthorize(\"hasRole('ADMIN')\") and gateway/service JWT checks. Unlocks identity governance, signing key metadata, and outbox administration.",
    restrictions: [
      "Cannot demote the last remaining ADMIN account (enforced via PostgreSQL advisory lock).",
      "Role transitions and revocations immediately invalidate target user JWTs via tokensValidAfter and Redis.",
      "Still subject to userId ownership isolation on standard tenant workflow/secret endpoints.",
    ],
  },
];

export const BACKEND_CAPABILITY_MATRIX: BackendCapabilityRow[] = [
  {
    id: "profile",
    area: "Session & Profile",
    endpointPattern: "/api/v1/users/profile, /api/v1/users/logout",
    enforcement: "Valid RS256 JWT + Redis revocation check",
    userAccess: "Own resources (userId)",
    adminAccess: "Own resources (userId)",
  },
  {
    id: "workflows",
    area: "Workflows, DAGs & Schedules",
    endpointPattern: "/api/v1/workflows/**, /api/v1/plans/**, /api/v1/ai/**",
    enforcement: "UserContext.getUserId() ownership check",
    userAccess: "Own resources (userId)",
    adminAccess: "Own resources (userId)",
  },
  {
    id: "secrets",
    area: "Tenant-Scoped Secrets",
    endpointPattern: "/api/v1/secrets/**",
    enforcement: "UserContext.getUserId() + AES-GCM cipher",
    userAccess: "Own resources (userId)",
    adminAccess: "Own resources (userId)",
  },
  {
    id: "observability",
    area: "Timeline, Analytics & Telemetry",
    endpointPattern: "/api/v1/timeline/**, /api/v1/analytics/**, /api/v1/observability/**",
    enforcement: "UserContext.getUserId() + correlation IDs",
    userAccess: "Own resources (userId)",
    adminAccess: "Own resources (userId)",
  },
  {
    id: "admin-auth",
    area: "Role Governance & Token Revocation",
    endpointPattern: "/api/v1/admin/auth/users/**",
    enforcement: "@PreAuthorize(\"hasRole('ADMIN')\")",
    userAccess: "Denied (403)",
    adminAccess: "Allowed (ADMIN)",
  },
  {
    id: "admin-keys",
    area: "RS256 Signing Key Metadata & Rotation",
    endpointPattern: "/api/v1/admin/auth/keys/**",
    enforcement: "@PreAuthorize(\"hasRole('ADMIN')\")",
    userAccess: "Denied (403)",
    adminAccess: "Allowed (ADMIN)",
  },
  {
    id: "admin-outbox",
    area: "Outbox Admin Control Plane",
    endpointPattern: "/api/v1/admin/outbox/orchestrator/**, /api/v1/admin/outbox/execution/**",
    enforcement: "requireAdminPrincipal (RS256 + ADMIN role)",
    userAccess: "Denied (403)",
    adminAccess: "Allowed (ADMIN)",
  },
];

/**
 * Infers the latest recorded role from AuthRoleAudit records by timestamp (and ID tie-breaker).
 * Returns null when no valid audit records exist (since no user-lookup endpoint exists).
 */
export function inferLatestRoleFromAudit(
  rows: AuthRoleAudit[],
): { role: string; email: string; updatedAt: string } | null {
  if (!Array.isArray(rows) || rows.length === 0) return null;
  let latest: AuthRoleAudit | null = null;
  let latestMs = -Infinity;

  for (const row of rows) {
    if (!row || typeof row.newRole !== "string" || !row.newRole.trim()) continue;
    const parsedMs = Date.parse(row.createdAt ?? "");
    const score = Number.isFinite(parsedMs) ? parsedMs : 0;
    if (
      latest === null ||
      score > latestMs ||
      (score === latestMs && row.id > latest.id)
    ) {
      latest = row;
      latestMs = score;
    }
  }

  if (!latest) return null;
  return {
    role: latest.newRole.trim(),
    email: latest.targetEmail,
    updatedAt: latest.createdAt,
  };
}
