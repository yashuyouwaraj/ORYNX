"use client";

import Link from "next/link";
import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import {
  Info,
  KeyRound,
  Lock,
  RefreshCw,
  Search,
  ShieldAlert,
  ShieldCheck,
  UserCog,
  X,
} from "lucide-react";
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { SectionHeader } from "@/components/ui/SectionHeader";
import { StatStrip, StatTile } from "@/components/ui/StatTile";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  getUserRoleAudit,
  revokeUserTokens,
  updateUserRole,
  verifyAdminAccess,
  verifyUserProfile,
} from "@/services/api";
import type { AuthRoleAudit } from "@/types/organization";
import {
  decodeJwtClaims,
  extractHttpStatus,
  isTokenExpired,
  parsePositiveUserId,
  sanitizeDisplayText,
  validateRoleUpdateInput,
} from "@/utils/organizationHelpers";
import {
  BACKEND_CAPABILITY_MATRIX,
  BACKEND_ROLES,
  inferLatestRoleFromAudit,
} from "@/utils/rbacHelpers";
import { formatFreshnessTime } from "@/utils/workerDashboardHelpers";
import { formatEpochTimestamp } from "@/utils/workflowManagementHelpers";

function readAuthToken(): string | undefined {
  if (typeof window === "undefined") return undefined;
  return (
    localStorage.getItem("orynx_token") ??
    localStorage.getItem("token") ??
    undefined
  );
}

export default function PermissionsView() {
  const [profileVerified, setProfileVerified] = useState<boolean | null>(null);
  const [adminStatus, setAdminStatus] = useState<
    "unknown" | "verified" | "forbidden" | "unauthorized"
  >("unknown");
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [lastUpdatedMs, setLastUpdatedMs] = useState<number | null>(null);

  // User access inspection & audit trail (ADMIN-only)
  const [lookupUserId, setLookupUserId] = useState("");
  const [inspectedUserId, setInspectedUserId] = useState<number | null>(null);
  const [roleAuditRows, setRoleAuditRows] = useState<AuthRoleAudit[]>([]);
  const [auditLoading, setAuditLoading] = useState(false);
  const [auditError, setAuditError] = useState<string | null>(null);
  const [actionBanner, setActionBanner] = useState<string | null>(null);

  // Role assignment modal
  const [roleModalOpen, setRoleModalOpen] = useState(false);
  const [roleTargetUserId, setRoleTargetUserId] = useState("");
  const [roleSelection, setRoleSelection] = useState<"USER" | "ADMIN">("USER");
  const [roleReason, setRoleReason] = useState("");
  const [roleConfirmed, setRoleConfirmed] = useState(false);
  const [roleFormError, setRoleFormError] = useState<string | null>(null);
  const [roleSubmitting, setRoleSubmitting] = useState(false);

  // Token revocation modal
  const [revokeModalOpen, setRevokeModalOpen] = useState(false);
  const [revokeTargetUserId, setRevokeTargetUserId] = useState("");
  const [revokeReason, setRevokeReason] = useState("");
  const [revokeConfirmed, setRevokeConfirmed] = useState(false);
  const [revokeFormError, setRevokeFormError] = useState<string | null>(null);
  const [revokeSubmitting, setRevokeSubmitting] = useState(false);

  const requestIdRef = useRef(0);
  const auditRequestIdRef = useRef(0);

  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener("focus", onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener("focus", onStoreChange);
      };
    },
    () => readAuthToken() ?? "",
    () => "",
  );
  const hasAuthToken = Boolean(authToken);

  const jwtClaims = useMemo(
    () => (authToken ? decodeJwtClaims(authToken) : null),
    [authToken],
  );
  const tokenExpired = useMemo(() => isTokenExpired(jwtClaims), [jwtClaims]);

  const resetAccessState = useCallback(() => {
    setProfileVerified(null);
    setAdminStatus("unknown");
    setLookupUserId("");
    setInspectedUserId(null);
    setRoleAuditRows([]);
    setAuditError(null);
    setActionBanner(null);
    setRoleModalOpen(false);
    setRoleTargetUserId("");
    setRoleReason("");
    setRoleConfirmed(false);
    setRoleFormError(null);
    setRevokeModalOpen(false);
    setRevokeTargetUserId("");
    setRevokeReason("");
    setRevokeConfirmed(false);
    setRevokeFormError(null);
    setLastUpdatedMs(null);
  }, []);

  const handleAuthFailureIfNeeded = useCallback(
    (err: unknown, isAdminAction = false): boolean => {
      const status = extractHttpStatus(err);
      if (status === 401) {
        resetAccessState();
        setError(
          "Session unauthorized or expired (401). Sign in again to verify access control.",
        );
        return true;
      }
      if (isAdminAction && status === 403) {
        setAdminStatus("forbidden");
        setRoleAuditRows([]);
        setInspectedUserId(null);
        setRoleModalOpen(false);
        setRevokeModalOpen(false);
        setActionBanner(null);
        return true;
      }
      return false;
    },
    [resetAccessState],
  );

  const loadRbacState = useCallback(
    async (isManual = false) => {
      const reqId = ++requestIdRef.current;
      const token = readAuthToken();

      if (!token) {
        resetAccessState();
        setError(null);
        setLoading(false);
        setRefreshing(false);
        return;
      }

      if (isManual) setRefreshing(true);
      setError(null);

      try {
        const [profileRes, adminRes] = await Promise.allSettled([
          verifyUserProfile(token),
          verifyAdminAccess(token),
        ]);

        if (reqId !== requestIdRef.current) return;

        const auth401 = [profileRes, adminRes].some(
          (r) => r.status === "rejected" && extractHttpStatus(r.reason) === 401,
        );
        if (auth401) {
          resetAccessState();
          setError(
            "Session unauthorized or expired (401). Sign in again to verify access control.",
          );
          setLoading(false);
          setRefreshing(false);
          return;
        }

        setProfileVerified(
          profileRes.status === "fulfilled" && Boolean(profileRes.value?.success),
        );

        if (adminRes.status === "fulfilled") {
          setAdminStatus("verified");
        } else {
          const code = extractHttpStatus(adminRes.reason);
          setAdminStatus(code === 403 ? "forbidden" : "unauthorized");
          setRoleAuditRows([]);
          setInspectedUserId(null);
        }

        if (profileRes.status === "rejected" && adminRes.status === "rejected") {
          setError(
            profileRes.reason instanceof Error
              ? sanitizeDisplayText(profileRes.reason.message)
              : "Unable to verify session access with auth-service.",
          );
        } else {
          setLastUpdatedMs(Date.now());
        }
      } catch (err) {
        if (reqId !== requestIdRef.current) return;
        setError(
          err instanceof Error
            ? sanitizeDisplayText(err.message)
            : "Failed to verify access control state.",
        );
      } finally {
        if (reqId === requestIdRef.current) {
          setLoading(false);
          setRefreshing(false);
        }
      }
    },
    [resetAccessState],
  );

  useEffect(() => {
    let cancelled = false;
    queueMicrotask(() => {
      if (!cancelled) {
        void loadRbacState(false);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [hasAuthToken, authToken, loadRbacState]);

  const handleLookupAudit = async (e: React.FormEvent) => {
    e.preventDefault();
    const targetId = parsePositiveUserId(lookupUserId);
    if (targetId === null) {
      setAuditError("Enter a valid positive integer User ID.");
      return;
    }
    const token = readAuthToken();
    if (!token) return;

    const auditReqId = ++auditRequestIdRef.current;
    setAuditLoading(true);
    setAuditError(null);
    try {
      const rows = await getUserRoleAudit(targetId, token);
      if (auditReqId !== auditRequestIdRef.current) return;
      setRoleAuditRows(rows);
      setInspectedUserId(targetId);
    } catch (err) {
      if (auditReqId !== auditRequestIdRef.current) return;
      if (handleAuthFailureIfNeeded(err, true)) return;
      setRoleAuditRows([]);
      setInspectedUserId(null);
      setAuditError(
        err instanceof Error
          ? sanitizeDisplayText(err.message)
          : "Failed to load role audit history.",
      );
    } finally {
      if (auditReqId === auditRequestIdRef.current) {
        setAuditLoading(false);
      }
    }
  };

  const closeRoleModal = () => {
    if (roleSubmitting) return;
    setRoleModalOpen(false);
    setRoleReason("");
    setRoleConfirmed(false);
    setRoleFormError(null);
  };

  const closeRevokeModal = () => {
    if (revokeSubmitting) return;
    setRevokeModalOpen(false);
    setRevokeReason("");
    setRevokeConfirmed(false);
    setRevokeFormError(null);
  };

  const handleConfirmRoleChange = async (e: React.FormEvent) => {
    e.preventDefault();
    if (roleSubmitting || !roleConfirmed) return;
    const validated = validateRoleUpdateInput(
      roleTargetUserId,
      roleSelection,
      roleReason,
    );
    if ("error" in validated) {
      setRoleFormError(validated.error);
      return;
    }
    const token = readAuthToken();
    if (!token) return;

    setRoleSubmitting(true);
    setRoleFormError(null);
    try {
      const audit = await updateUserRole(
        validated.userId,
        { role: validated.role, reason: validated.reason },
        token,
      );
      setRoleModalOpen(false);
      setRoleReason("");
      setRoleConfirmed(false);
      if (
        jwtClaims?.userId !== null &&
        jwtClaims?.userId !== undefined &&
        validated.userId === jwtClaims.userId &&
        validated.role === "USER"
      ) {
        resetAccessState();
        setError(
          "Your role was updated to USER and your session tokens were revoked. Sign in again.",
        );
        return;
      }
      setActionBanner(
        `Role updated for user #${audit.targetUserId} (${audit.previousRole ?? "NONE"} -> ${audit.newRole}). Active tokens revoked.`,
      );
      if (inspectedUserId === validated.userId) {
        const updatedRows = await getUserRoleAudit(validated.userId, token);
        setRoleAuditRows(updatedRows);
      }
    } catch (err) {
      if (handleAuthFailureIfNeeded(err, true)) return;
      setRoleFormError(
        err instanceof Error
          ? sanitizeDisplayText(err.message)
          : "Role assignment failed.",
      );
    } finally {
      setRoleSubmitting(false);
    }
  };

  const handleConfirmRevocation = async (e: React.FormEvent) => {
    e.preventDefault();
    if (revokeSubmitting || !revokeConfirmed) return;
    const targetId = parsePositiveUserId(revokeTargetUserId);
    if (targetId === null) {
      setRevokeFormError("Target user ID must be a valid positive integer.");
      return;
    }
    const token = readAuthToken();
    if (!token) return;

    setRevokeSubmitting(true);
    setRevokeFormError(null);
    try {
      const result = await revokeUserTokens(
        targetId,
        revokeReason.trim() || undefined,
        token,
      );
      setRevokeModalOpen(false);
      setRevokeReason("");
      setRevokeConfirmed(false);
      if (
        jwtClaims?.userId !== null &&
        jwtClaims?.userId !== undefined &&
        targetId === jwtClaims.userId
      ) {
        resetAccessState();
        setError(
          "All active tokens for your account were revoked. Sign in again.",
        );
        return;
      }
      setActionBanner(
        `Revoked all active tokens for user #${result.userId} (valid after ${result.tokensValidAfter}).`,
      );
    } catch (err) {
      if (handleAuthFailureIfNeeded(err, true)) return;
      setRevokeFormError(
        err instanceof Error
          ? sanitizeDisplayText(err.message)
          : "Token revocation failed.",
      );
    } finally {
      setRevokeSubmitting(false);
    }
  };

  const inferredTargetRole = useMemo(
    () => inferLatestRoleFromAudit(roleAuditRows),
    [roleAuditRows],
  );

  const verifiedRoleLabel = !hasAuthToken
    ? "Unauthenticated"
    : adminStatus === "verified"
      ? "ADMIN (Verified)"
      : adminStatus === "forbidden"
        ? "USER (Verified)"
        : profileVerified
          ? "Authenticated"
          : "Unverified";

  const isAdminRole =
    hasAuthToken &&
    (jwtClaims?.role?.toUpperCase() === "ADMIN" || adminStatus === "verified") &&
    adminStatus !== "forbidden";

  if (!loading && !isAdminRole) {
    return (
      <div className="space-y-4">
        <PageHeader
          breadcrumbs={[{ label: "OrynX", href: "/workspace" }, { label: "Permissions" }]}
          title="RBAC & Permissions"
          subtitle="Platform administrator access required"
        />
        <div className="rounded-xl border border-[#E06C75]/35 bg-[#0C1628] p-6">
          <div className="flex items-start gap-3">
            <ShieldAlert className="mt-0.5 h-5 w-5 shrink-0 text-[#E06C75]" aria-hidden="true" />
            <div className="space-y-2">
              <h2 className="text-base font-semibold text-[#F1F5FA]">
                Administrator Access Required (403)
              </h2>
              <p className="text-sm text-[#9FB1CA]">
                RBAC policy inspection, role assignment, and token revocation are restricted to authenticated <code className="font-mono text-[#F7B267]">ADMIN</code> operators.
              </p>
              <Link
                href="/workspace"
                className="inline-flex items-center rounded-md border border-[#243656] bg-[#12203A] px-3 py-1.5 text-xs font-medium text-[#F1F5FA] hover:border-[#F59E3F]/60"
              >
                Return to Workspace
              </Link>
            </div>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="space-y-4">
      <PageHeader
        breadcrumbs={[{ label: "OrynX", href: "/" }, { label: "Permissions" }]}
        title="RBAC & Permissions"
        subtitle="Backend-enforced role model, endpoint authorization boundaries, and audited access governance"
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {lastUpdatedMs !== null && (
              <span className="font-mono text-[11px] text-[#7489A8]">
                Updated: {formatFreshnessTime(lastUpdatedMs)}
              </span>
            )}
            <Button
              variant="outlined"
              size="small"
              onClick={() => void loadRbacState(true)}
              disabled={refreshing}
              startIcon={
                <RefreshCw
                  className={`h-3.5 w-3.5 ${refreshing ? "animate-spin" : ""}`}
                />
              }
            >
              {refreshing ? "Refreshing…" : "Refresh"}
            </Button>
          </div>
        }
      />

      {/* Honest Backend RBAC Architecture Notice */}
      <div className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]">
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
        <p className="leading-relaxed">
          <span className="font-medium text-[#F1F5FA]">
            Static two-role enforcement:
          </span>{" "}
          OrynX enforces <span className="font-mono text-[#F1F5FA]">USER</span>{" "}
          and <span className="font-mono text-[#F1F5FA]">ADMIN</span> roles via
          RS256 JWTs, Spring{" "}
          <span className="font-mono text-[#F1F5FA]">@PreAuthorize</span>, and
          Redis token revocation. Custom role creation, granular permission
          strings, and full user directory listing are not supported by the
          backend.
        </p>
      </div>

      <StatStrip>
        <StatTile
          label="Authorization Model"
          value="Static RBAC"
          meta="USER & ADMIN roles only"
          icon={<Lock className="h-3.5 w-3.5" />}
        />
        <StatTile
          label="Supported Roles"
          value={BACKEND_ROLES.length}
          meta="Custom roles unsupported"
          icon={<UserCog className="h-3.5 w-3.5" />}
        />
        <StatTile
          label="Active Session Role"
          value={verifiedRoleLabel}
          meta={
            tokenExpired
              ? "JWT expired locally"
              : jwtClaims?.userId !== null && jwtClaims?.userId !== undefined
                ? `User #${jwtClaims.userId} · backend-checked`
                : "Checked via /api/v1/users/*"
          }
          tone={
            adminStatus === "verified" && !tokenExpired
              ? "success"
              : hasAuthToken && !tokenExpired
                ? "info"
                : "warning"
          }
          icon={<ShieldCheck className="h-3.5 w-3.5" />}
        />
        <StatTile
          label="Enforcement Boundary"
          value="RS256 + Redis"
          meta="Server-side JWKS & revocation"
          icon={<KeyRound className="h-3.5 w-3.5" />}
        />
      </StatStrip>

      {hasAuthToken && loading ? (
        <LoadingSkeleton rows={4} />
      ) : hasAuthToken && error ? (
        <ErrorState
          title="Unable to verify session access"
          message={error}
          onRetry={() => void loadRbacState(true)}
        />
      ) : null}

      {/* Section 1: Backend-Supported Roles */}
      <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <SectionHeader
          title="Backend-Supported Roles"
          subtitle="Static roles recognized by auth-service, gateway-service, orchestrator-service, and execution-service"
          count={BACKEND_ROLES.length}
        />
        <div className="mt-3 grid grid-cols-1 gap-3 md:grid-cols-2">
          {BACKEND_ROLES.map((def) => (
            <div
              key={def.role}
              className="rounded-md border border-[#243656] bg-[#12203A] p-3.5"
            >
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <span className="font-mono text-sm font-semibold text-[#F1F5FA]">
                    {def.role}
                  </span>
                  <span className="rounded border border-[#344D78] bg-[#182948] px-1.5 py-0.5 font-mono text-[10px] text-[#9FB1CA]">
                    {def.authority}
                  </span>
                </div>
                <StatusBadge
                  status={def.role === "ADMIN" ? "COMPLETED" : "RUNNING"}
                  label={def.role === "ADMIN" ? "OPERATOR" : "STANDARD"}
                />
              </div>
              <p className="mt-2 text-xs leading-relaxed text-[#9FB1CA]">
                {def.summary}
              </p>
              <ul className="mt-2.5 space-y-1 border-t border-[#243656]/70 pt-2 text-[11px] text-[#7489A8]">
                {def.restrictions.map((r) => (
                  <li key={r} className="flex items-start gap-1.5">
                    <span className="mt-1 h-1 w-1 shrink-0 rounded-full bg-[#D6A35D]" />
                    <span>{r}</span>
                  </li>
                ))}
              </ul>
            </div>
          ))}
        </div>
      </section>

      {/* Section 2: Honest Endpoint Capability Map */}
      <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <SectionHeader
          title="Verified Endpoint Enforcement Map"
          subtitle="Actual backend route protection — OrynX does not implement granular permission strings or resource ACLs"
          count={BACKEND_CAPABILITY_MATRIX.length}
        />
        <div className="mt-3 overflow-x-auto rounded-md border border-[#243656]">
          <table className="w-full text-left text-xs">
            <thead className="border-b border-[#243656] bg-[#12203A] text-[11px] uppercase tracking-wider text-[#7489A8]">
              <tr>
                <th className="px-3 py-2 font-medium">Resource Area</th>
                <th className="px-3 py-2 font-medium">Backend Endpoints</th>
                <th className="px-3 py-2 font-medium">Mechanism</th>
                <th className="px-3 py-2 font-medium">USER</th>
                <th className="px-3 py-2 font-medium">ADMIN</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[#243656]/70 bg-[#0C1628]">
              {BACKEND_CAPABILITY_MATRIX.map((row) => (
                <tr
                  key={row.id}
                  className="transition-colors hover:bg-[#12203A]/70"
                >
                  <td className="px-3 py-2 font-medium text-[#F1F5FA]">
                    {row.area}
                  </td>
                  <td className="px-3 py-2 font-mono text-[11px] text-[#9FB1CA]">
                    {row.endpointPattern}
                  </td>
                  <td className="px-3 py-2 font-mono text-[11px] text-[#7489A8]">
                    {row.enforcement}
                  </td>
                  <td className="px-3 py-2">
                    <span
                      className={`font-mono text-[11px] ${
                        row.userAccess.startsWith("Denied")
                          ? "text-[#E4B87A]"
                          : "text-[#F7B267]"
                      }`}
                    >
                      {row.userAccess}
                    </span>
                  </td>
                  <td className="px-3 py-2 font-mono text-[11px] text-[#F7B267]">
                    {row.adminAccess}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      {/* Section 3: User Access Management & Security Audit (Backend-Verified ADMIN) */}
      <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
        <SectionHeader
          title="User Access Management & Audit"
          subtitle="Inspect role audit history, assign USER/ADMIN roles, and revoke active JWTs via /api/v1/admin/auth/users/**"
          actions={
            adminStatus === "verified" ? (
              <div className="flex flex-wrap items-center gap-2">
                <Button
                  variant="outlined"
                  size="small"
                  onClick={() => {
                    setRoleFormError(null);
                    setRoleConfirmed(false);
                    if (inspectedUserId !== null) {
                      setRoleTargetUserId(String(inspectedUserId));
                    }
                    setRoleModalOpen(true);
                  }}
                >
                  Assign Role
                </Button>
                <Button
                  variant="outlined"
                  size="small"
                  color="warning"
                  onClick={() => {
                    setRevokeFormError(null);
                    setRevokeConfirmed(false);
                    if (inspectedUserId !== null) {
                      setRevokeTargetUserId(String(inspectedUserId));
                    }
                    setRevokeModalOpen(true);
                  }}
                >
                  Revoke Tokens
                </Button>
              </div>
            ) : null
          }
        />

        {actionBanner && (
          <div className="mt-3 flex items-center justify-between rounded-md border border-[#F59E3F]/45 bg-[#F59E3F]/15 px-3 py-2 text-xs text-[#F1F5FA]">
            <span>{actionBanner}</span>
            <button
              type="button"
              aria-label="Dismiss access notice"
              onClick={() => setActionBanner(null)}
              className="text-[#9FB1CA] hover:text-[#F1F5FA]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        )}

        {!hasAuthToken ? (
          <div className="mt-3">
            <ErrorState
              title="Authentication required"
              message="Sign in to verify your session role and access RBAC governance controls."
            />
          </div>
        ) : adminStatus !== "verified" ? (
          <div className="mt-3 flex items-start gap-2.5 rounded-md border border-[#243656] bg-[#12203A] p-3 text-xs text-[#9FB1CA]">
            <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-[#D6A35D]" />
            <div>
              <p className="font-medium text-[#F1F5FA]">
                Administrator authorization required (verified by backend)
              </p>
              <p className="mt-0.5">
                {adminStatus === "forbidden"
                  ? "Your current account returned 403 Forbidden from /api/v1/users/admin. Role assignment, audit lookup, and token revocation require ADMIN."
                  : "Admin access could not be verified against /api/v1/users/admin."}
              </p>
            </div>
          </div>
        ) : (
          <div className="mt-3 space-y-3">
            <form
              onSubmit={(e) => void handleLookupAudit(e)}
              className="flex flex-wrap items-center gap-2"
            >
              <div className="relative w-64">
                <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#7489A8]" />
                <input
                  type="text"
                  inputMode="numeric"
                  value={lookupUserId}
                  onChange={(e) => setLookupUserId(e.target.value)}
                  placeholder="Lookup User ID (e.g. 1)…"
                  aria-label="Lookup user role audit by User ID"
                  className="h-8 w-full rounded-md border border-[#243656] bg-[#12203A] pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
                />
              </div>
              <Button
                type="submit"
                variant="outlined"
                size="small"
                disabled={auditLoading}
              >
                {auditLoading ? "Loading…" : "Inspect Audit History"}
              </Button>
            </form>

            {auditError && (
              <ErrorState
                title="Role audit lookup failed"
                message={auditError}
              />
            )}

            {inspectedUserId !== null && !auditError && (
              <div className="space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-[#243656] bg-[#12203A] px-3 py-2 text-xs">
                  <div className="flex flex-wrap items-center gap-3">
                    <span className="font-mono text-[#F1F5FA]">
                      Target User #{inspectedUserId}
                    </span>
                    {inferredTargetRole ? (
                      <span className="text-[#9FB1CA]">
                        Latest audited role:{" "}
                        <span className="font-mono text-[#F7B267]">
                          {sanitizeDisplayText(inferredTargetRole.role, 16)}
                        </span>{" "}
                        ({sanitizeDisplayText(inferredTargetRole.email, 48)})
                      </span>
                    ) : (
                      <span className="text-[#7489A8]">
                        No role transition audit records found
                      </span>
                    )}
                  </div>
                </div>

                {roleAuditRows.length === 0 ? (
                  <EmptyState
                    title={`No audit history for user #${inspectedUserId}`}
                    description="No role changes have been recorded in auth_role_audit for this user ID."
                  />
                ) : (
                  <div className="overflow-x-auto rounded-md border border-[#243656]">
                    <table className="w-full text-left text-xs">
                      <thead className="border-b border-[#243656] bg-[#12203A] text-[11px] uppercase tracking-wider text-[#7489A8]">
                        <tr>
                          <th className="px-3 py-2 font-medium">Action</th>
                          <th className="px-3 py-2 font-medium">Transition</th>
                          <th className="px-3 py-2 font-medium">Actor</th>
                          <th className="px-3 py-2 font-medium">Reason</th>
                          <th className="px-3 py-2 font-medium">Timestamp</th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-[#243656]/70 bg-[#0C1628]">
                        {roleAuditRows.map((row) => (
                          <tr key={row.id}>
                            <td className="px-3 py-2 font-mono text-[#F1F5FA]">
                              {sanitizeDisplayText(row.action, 32)}
                            </td>
                            <td className="px-3 py-2 font-mono text-[#F7B267]">
                              {sanitizeDisplayText(row.previousRole ?? "NONE", 16)}{" "}
                              → {sanitizeDisplayText(row.newRole, 16)}
                            </td>
                            <td className="px-3 py-2 font-mono text-[#9FB1CA]">
                              {sanitizeDisplayText(row.initiatedBy, 64)}
                            </td>
                            <td className="px-3 py-2 text-[#9FB1CA]">
                              {sanitizeDisplayText(row.reason ?? "—", 120)}
                            </td>
                            <td className="px-3 py-2 font-mono text-[#7489A8]">
                              {formatEpochTimestamp(
                                Date.parse(row.createdAt) || 0,
                              )}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            )}
          </div>
        )}
      </section>

      {/* Role Assignment Confirmation Dialog */}
      <Dialog
        open={roleModalOpen}
        onClose={closeRoleModal}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleConfirmRoleChange(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Assign User Role (Audited)
          </h2>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Enforced by{" "}
            <span className="font-mono text-[#F1F5FA]">
              AdminAuthController
            </span>
            . Immediately revokes existing JWTs for the target user.
          </p>
          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="rbac-role-userid"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Target User ID
              </label>
              <input
                id="rbac-role-userid"
                type="text"
                inputMode="numeric"
                value={roleTargetUserId}
                onChange={(e) => setRoleTargetUserId(e.target.value)}
                placeholder="e.g. 2"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <div>
              <label
                htmlFor="rbac-role-select"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Target Role
              </label>
              <select
                id="rbac-role-select"
                value={roleSelection}
                onChange={(e) =>
                  setRoleSelection(e.target.value as "USER" | "ADMIN")
                }
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              >
                <option value="USER">USER</option>
                <option value="ADMIN">ADMIN</option>
              </select>
            </div>
            {jwtClaims?.userId !== null &&
              jwtClaims?.userId !== undefined &&
              roleTargetUserId.trim() === String(jwtClaims.userId) &&
              roleSelection === "USER" && (
                <p className="rounded border border-[#D6A35D]/45 bg-[#D6A35D]/10 px-2.5 py-1.5 text-[11px] text-[#E4B87A]">
                  Self-demotion warning: Demoting your own account revokes your
                  current session and removes ADMIN privileges. The backend also
                  blocks demoting the last remaining ADMIN.
                </p>
              )}
            <div>
              <label
                htmlFor="rbac-role-reason"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Audit Reason (Required)
              </label>
              <input
                id="rbac-role-reason"
                type="text"
                value={roleReason}
                onChange={(e) => setRoleReason(e.target.value)}
                placeholder="Reason logged in auth_role_audit"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <label className="flex items-start gap-2 text-[11px] text-[#9FB1CA]">
              <input
                type="checkbox"
                checked={roleConfirmed}
                onChange={(e) => setRoleConfirmed(e.target.checked)}
                className="mt-0.5 accent-[#F59E3F]"
              />
              <span>
                I confirm this role transition and understand it immediately
                revokes active tokens for the target user.
              </span>
            </label>
            {roleFormError && (
              <p className="text-xs text-[#E4B87A]">{roleFormError}</p>
            )}
          </div>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={closeRoleModal}
              disabled={roleSubmitting}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={roleSubmitting || !roleConfirmed}
            >
              {roleSubmitting ? "Updating…" : "Confirm Role Assignment"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Token Revocation Confirmation Dialog */}
      <Dialog
        open={revokeModalOpen}
        onClose={closeRevokeModal}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleConfirmRevocation(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Revoke All User Tokens
          </h2>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Invalidates all active RS256 JWTs issued before now for the target
            user across Redis and PostgreSQL.
          </p>
          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="rbac-revoke-userid"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Target User ID
              </label>
              <input
                id="rbac-revoke-userid"
                type="text"
                inputMode="numeric"
                value={revokeTargetUserId}
                onChange={(e) => setRevokeTargetUserId(e.target.value)}
                placeholder="e.g. 2"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <div>
              <label
                htmlFor="rbac-revoke-reason"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Reason (Optional)
              </label>
              <input
                id="rbac-revoke-reason"
                type="text"
                value={revokeReason}
                onChange={(e) => setRevokeReason(e.target.value)}
                placeholder="e.g. Compromised credentials"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <label className="flex items-start gap-2 text-[11px] text-[#9FB1CA]">
              <input
                type="checkbox"
                checked={revokeConfirmed}
                onChange={(e) => setRevokeConfirmed(e.target.checked)}
                className="mt-0.5 accent-[#D6A35D]"
              />
              <span>
                I confirm immediate revocation of all active sessions for this
                user ID.
              </span>
            </label>
            {revokeFormError && (
              <p className="text-xs text-[#E4B87A]">{revokeFormError}</p>
            )}
          </div>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={closeRevokeModal}
              disabled={revokeSubmitting}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              color="error"
              disabled={revokeSubmitting || !revokeConfirmed}
            >
              {revokeSubmitting ? "Revoking…" : "Confirm Revocation"}
            </Button>
          </div>
        </form>
      </Dialog>
    </div>
  );
}
