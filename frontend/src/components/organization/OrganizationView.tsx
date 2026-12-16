"use client";

import Link from "next/link";
import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import IconButton from "@mui/material/IconButton";
import {
  Building2,
  Info,
  KeyRound,
  Plus,
  RefreshCw,
  Search,
  ShieldAlert,
  ShieldCheck,
  Trash2,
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
  createOrUpdateTenantSecret,
  deleteTenantSecret,
  getAnalytics,
  getDashboardSummary,
  getSigningKeyMetadata,
  getTenantSecrets,
  getUserRoleAudit,
  revokeUserTokens,
  updateUserRole,
  verifyAdminAccess,
  verifyUserProfile,
} from "@/services/api";
import type { Analytics } from "@/types/analytics";
import type {
  AuthRoleAudit,
  SecretMetadata,
  SecretSortKey,
  SigningKeyMetadata,
} from "@/types/organization";
import type { DashboardSummary } from "@/types/workflow";
import {
  decodeJwtClaims,
  extractHttpStatus,
  filterAndSortSecrets,
  isTokenExpired,
  sanitizeDisplayText,
  validateRoleUpdateInput,
  validateSecretInput,
} from "@/utils/organizationHelpers";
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

export default function OrganizationView() {
  const [summary, setSummary] = useState<DashboardSummary | null>(null);
  const [analytics, setAnalytics] = useState<Analytics | null>(null);
  const [secrets, setSecrets] = useState<SecretMetadata[]>([]);
  const [signingKeys, setSigningKeys] = useState<SigningKeyMetadata | null>(
    null,
  );
  const [profileVerified, setProfileVerified] = useState<boolean | null>(null);
  const [adminStatus, setAdminStatus] = useState<
    "unknown" | "verified" | "forbidden" | "unauthorized"
  >("unknown");

  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [secretsError, setSecretsError] = useState<string | null>(null);
  const [partialFailures, setPartialFailures] = useState(0);
  const [lastUpdatedMs, setLastUpdatedMs] = useState<number | null>(null);

  // Secrets search/sort & modal state
  const [secretSearch, setSecretSearch] = useState("");
  const [secretSort, setSecretSort] = useState<SecretSortKey>("updated_desc");
  const [createSecretOpen, setCreateSecretOpen] = useState(false);
  const [newSecretKey, setNewSecretKey] = useState("");
  const [newSecretValue, setNewSecretValue] = useState("");
  const [secretFormError, setSecretFormError] = useState<string | null>(null);
  const [secretSaving, setSecretSaving] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<SecretMetadata | null>(null);
  const [deletingSecret, setDeletingSecret] = useState(false);
  const [secretBanner, setSecretBanner] = useState<string | null>(null);

  // Admin governance state (backed by /api/v1/admin/auth/**)
  const [lookupUserId, setLookupUserId] = useState("");
  const [roleAuditRows, setRoleAuditRows] = useState<AuthRoleAudit[]>([]);
  const [auditLoading, setAuditLoading] = useState(false);
  const [auditError, setAuditError] = useState<string | null>(null);
  const [inspectedUserId, setInspectedUserId] = useState<number | null>(null);

  const [roleModalOpen, setRoleModalOpen] = useState(false);
  const [roleTargetUserId, setRoleTargetUserId] = useState("");
  const [roleSelection, setRoleSelection] = useState<"USER" | "ADMIN">("USER");
  const [roleReason, setRoleReason] = useState("");
  const [roleFormError, setRoleFormError] = useState<string | null>(null);
  const [roleSubmitting, setRoleSubmitting] = useState(false);

  const [revokeModalOpen, setRevokeModalOpen] = useState(false);
  const [revokeTargetUserId, setRevokeTargetUserId] = useState("");
  const [revokeReason, setRevokeReason] = useState("");
  const [revokeFormError, setRevokeFormError] = useState<string | null>(null);
  const [revokeSubmitting, setRevokeSubmitting] = useState(false);
  const [adminBanner, setAdminBanner] = useState<string | null>(null);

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
  const tokenExpired = useMemo(
    () => isTokenExpired(jwtClaims),
    [jwtClaims],
  );

  const resetTenantState = useCallback(() => {
    setSummary(null);
    setAnalytics(null);
    setSecrets([]);
    setSigningKeys(null);
    setProfileVerified(null);
    setAdminStatus("unknown");
    setRoleAuditRows([]);
    setInspectedUserId(null);
    setLookupUserId("");
    setSecretsError(null);
    setAuditError(null);
    setPartialFailures(0);
    setLastUpdatedMs(null);
    setCreateSecretOpen(false);
    setNewSecretKey("");
    setNewSecretValue("");
    setSecretFormError(null);
    setDeleteTarget(null);
    setSecretBanner(null);
    setSecretSearch("");
    setRoleModalOpen(false);
    setRoleTargetUserId("");
    setRoleReason("");
    setRoleFormError(null);
    setRevokeModalOpen(false);
    setRevokeTargetUserId("");
    setRevokeReason("");
    setRevokeFormError(null);
    setAdminBanner(null);
  }, []);

  const closeSecretDialog = useCallback(() => {
    if (secretSaving) return;
    setCreateSecretOpen(false);
    setNewSecretKey("");
    setNewSecretValue("");
    setSecretFormError(null);
  }, [secretSaving]);

  const handleAuthFailureIfNeeded = useCallback(
    (err: unknown, isAdminAction = false): boolean => {
      const status = extractHttpStatus(err);
      if (status === 401) {
        resetTenantState();
        setError(
          "Session unauthorized or expired (401). Sign in again to access tenant data.",
        );
        return true;
      }
      if (isAdminAction && status === 403) {
        setAdminStatus("forbidden");
        setSigningKeys(null);
        setRoleAuditRows([]);
        setInspectedUserId(null);
        setRoleModalOpen(false);
        setRevokeModalOpen(false);
        setAdminBanner(null);
        return true;
      }
      return false;
    },
    [resetTenantState],
  );

  const loadOrganizationData = useCallback(
    async (isManual = false) => {
      const reqId = ++requestIdRef.current;
      const token = readAuthToken();

      if (!token) {
        resetTenantState();
        setError(null);
        setLoading(false);
        setRefreshing(false);
        return;
      }

      if (isManual) setRefreshing(true);
      setError(null);
      setSecretsError(null);

      try {
        const results = await Promise.allSettled([
          verifyUserProfile(token),
          verifyAdminAccess(token),
          getDashboardSummary(token),
          getAnalytics(token),
          getTenantSecrets(token),
        ]);

        if (reqId !== requestIdRef.current) return;

        const [profileRes, adminRes, summaryRes, analyticsRes, secretsRes] =
          results;

        const auth401 = results.some(
          (r) => r.status === "rejected" && extractHttpStatus(r.reason) === 401,
        );

        if (auth401) {
          resetTenantState();
          setError(
            "Session unauthorized or expired (401). Sign in again to access tenant data.",
          );
          setLoading(false);
          setRefreshing(false);
          return;
        }

        if (profileRes.status === "fulfilled") {
          setProfileVerified(Boolean(profileRes.value?.success));
        } else {
          setProfileVerified(false);
        }

        let resolvedAdminStatus:
          | "unknown"
          | "verified"
          | "forbidden"
          | "unauthorized" = "unknown";
        if (adminRes.status === "fulfilled") {
          resolvedAdminStatus = "verified";
          setAdminStatus("verified");
        } else {
          const code = extractHttpStatus(adminRes.reason);
          resolvedAdminStatus = code === 403 ? "forbidden" : "unauthorized";
          setAdminStatus(resolvedAdminStatus);
          setSigningKeys(null);
        }

        if (summaryRes.status === "fulfilled") {
          setSummary(summaryRes.value);
        }
        if (analyticsRes.status === "fulfilled") {
          setAnalytics(analyticsRes.value);
        }
        if (secretsRes.status === "fulfilled") {
          setSecrets(Array.isArray(secretsRes.value) ? secretsRes.value : []);
          setSecretsError(null);
        } else {
          setSecretsError(
            secretsRes.reason instanceof Error
              ? sanitizeDisplayText(secretsRes.reason.message)
              : "Failed to load tenant secrets.",
          );
        }

        // Only fetch signing key metadata if backend verified ADMIN access
        if (resolvedAdminStatus === "verified") {
          try {
            const keys = await getSigningKeyMetadata(token);
            if (reqId === requestIdRef.current) {
              setSigningKeys(keys);
            }
          } catch {
            if (reqId === requestIdRef.current) {
              setSigningKeys(null);
            }
          }
        }

        // Count core data failures (excluding expected 403 on admin probe for regular users)
        const nonAdminResults = [profileRes, summaryRes, analyticsRes, secretsRes];
        const failedCount = nonAdminResults.filter(
          (r) => r.status === "rejected",
        ).length;
        setPartialFailures(failedCount);

        if (failedCount === nonAdminResults.length) {
          resetTenantState();
          const reason =
            profileRes.status === "rejected" ? profileRes.reason : null;
          setError(
            reason instanceof Error
              ? sanitizeDisplayText(reason.message)
              : "Unable to reach OrynX backend services.",
          );
        } else {
          setLastUpdatedMs(Date.now());
        }
      } catch (err) {
        if (reqId !== requestIdRef.current) return;
        setError(
          err instanceof Error
            ? sanitizeDisplayText(err.message)
            : "Failed to load tenant context.",
        );
      } finally {
        if (reqId === requestIdRef.current) {
          setLoading(false);
          setRefreshing(false);
        }
      }
    },
    [resetTenantState],
  );

  useEffect(() => {
    let cancelled = false;
    queueMicrotask(() => {
      if (!cancelled) {
        void loadOrganizationData(false);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [hasAuthToken, authToken, loadOrganizationData]);

  const visibleSecrets = useMemo(
    () => filterAndSortSecrets(secrets, secretSearch, secretSort),
    [secrets, secretSearch, secretSort],
  );

  const handleSaveSecret = async (e: React.FormEvent) => {
    e.preventDefault();
    if (secretSaving) return;
    const validationErr = validateSecretInput(newSecretKey, newSecretValue);
    if (validationErr) {
      setSecretFormError(validationErr);
      return;
    }
    const token = readAuthToken();
    if (!token) {
      setSecretFormError("Authentication token is required.");
      return;
    }

    setSecretSaving(true);
    setSecretFormError(null);
    try {
      const saved = await createOrUpdateTenantSecret(
        { secretKey: newSecretKey.trim(), value: newSecretValue },
        token,
      );
      setCreateSecretOpen(false);
      setNewSecretKey("");
      setNewSecretValue("");
      setSecretBanner(
        `Saved secret "${sanitizeDisplayText(saved.secretKey)}" (v${saved.keyVersion}).`,
      );
      await loadOrganizationData(false);
    } catch (err) {
      if (handleAuthFailureIfNeeded(err)) {
        setCreateSecretOpen(false);
        setNewSecretKey("");
        setNewSecretValue("");
        return;
      }
      setSecretFormError(
        err instanceof Error
          ? sanitizeDisplayText(err.message)
          : "Failed to save secret.",
      );
    } finally {
      setSecretSaving(false);
    }
  };

  const handleConfirmDeleteSecret = async () => {
    if (!deleteTarget || deletingSecret) return;
    const token = readAuthToken();
    if (!token) return;
    setDeletingSecret(true);
    try {
      await deleteTenantSecret(deleteTarget.id, token);
      const removedKey = deleteTarget.secretKey;
      setDeleteTarget(null);
      setSecretBanner(`Deleted secret "${sanitizeDisplayText(removedKey)}".`);
      await loadOrganizationData(false);
    } catch (err) {
      setDeleteTarget(null);
      if (handleAuthFailureIfNeeded(err)) return;
      setSecretsError(
        err instanceof Error
          ? sanitizeDisplayText(err.message)
          : "Failed to delete secret.",
      );
    } finally {
      setDeletingSecret(false);
    }
  };

  const handleLookupRoleAudit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = lookupUserId.trim();
    if (!/^\d+$/.test(trimmed) || Number(trimmed) <= 0) {
      setAuditError("Enter a valid positive integer User ID.");
      return;
    }
    const targetId = Number(trimmed);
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

  const handleSubmitRoleUpdate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (roleSubmitting) return;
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
      setAdminBanner(
        `Updated user #${audit.targetUserId} role (${audit.previousRole ?? "UNKNOWN"} -> ${audit.newRole}).`,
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
          : "Role update failed.",
      );
    } finally {
      setRoleSubmitting(false);
    }
  };

  const handleSubmitRevokeTokens = async (e: React.FormEvent) => {
    e.preventDefault();
    if (revokeSubmitting) return;
    const trimmedId = revokeTargetUserId.trim();
    if (!/^\d+$/.test(trimmedId) || Number(trimmedId) <= 0) {
      setRevokeFormError("Target user ID must be a positive integer.");
      return;
    }
    const token = readAuthToken();
    if (!token) return;

    setRevokeSubmitting(true);
    setRevokeFormError(null);
    try {
      const result = await revokeUserTokens(
        Number(trimmedId),
        revokeReason.trim() || undefined,
        token,
      );
      setRevokeModalOpen(false);
      setRevokeReason("");
      setAdminBanner(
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

  const tenantLabel =
    jwtClaims?.userId !== null && jwtClaims?.userId !== undefined
      ? `User #${jwtClaims.userId}`
      : hasAuthToken
        ? "Authenticated Session"
        : "Unauthenticated";

  const successRateText =
    analytics && Number.isFinite(analytics.workflowSuccessRate)
      ? `${analytics.workflowSuccessRate.toFixed(1)}%`
      : "—";

  const isAdminRole =
    hasAuthToken &&
    (jwtClaims?.role?.toUpperCase() === "ADMIN" || adminStatus === "verified") &&
    adminStatus !== "forbidden";

  if (!loading && !isAdminRole) {
    return (
      <div className="space-y-4">
        <PageHeader
          breadcrumbs={[{ label: "OrynX", href: "/workspace" }, { label: "Organization" }]}
          title="Tenant & Organization"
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
                Organization governance, tenant secret administration, and identity metadata are restricted to authenticated <code className="font-mono text-[#F7B267]">ADMIN</code> operators.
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
        breadcrumbs={[{ label: "OrynX", href: "/" }, { label: "Organization" }]}
        title="Tenant & Organization"
        subtitle="Current tenant isolation context, scoped secrets metadata, and backend-enforced identity governance"
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {lastUpdatedMs !== null && (
              <span className="font-mono text-[11px] text-[#7489A8]">
                Updated: {formatFreshnessTime(lastUpdatedMs)}
                {partialFailures > 0
                  ? ` (${partialFailures} source${partialFailures === 1 ? "" : "s"} degraded)`
                  : ""}
              </span>
            )}
            <Button
              variant="outlined"
              size="small"
              onClick={() => void loadOrganizationData(true)}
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

      {/* Honest Single-Tenant Architecture Notice */}
      <div className="flex items-start gap-2.5 rounded-lg border border-[#243656] bg-[#0C1628] px-3.5 py-2.5 text-xs text-[#9FB1CA]">
        <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[#F7B267]" />
        <p className="leading-relaxed">
          <span className="font-medium text-[#F1F5FA]">
            Single-tenant user isolation:
          </span>{" "}
          OrynX currently scopes workflows, executions, and secrets to the
          authenticated <span className="font-mono text-[#F1F5FA]">userId</span>{" "}
          context. Multi-organization switching, organization creation, and full
          member directory listing are not yet supported by{" "}
          <span className="font-mono text-[#F1F5FA]">auth-service</span> or{" "}
          <span className="font-mono text-[#F1F5FA]">gateway-service</span>.
        </p>
      </div>

      {!hasAuthToken && (
        <ErrorState
          title="Authentication required"
          message="No active session token was found in browser storage. Sign in to view your tenant context, scoped secrets, and workflow metrics."
        />
      )}

      {hasAuthToken && loading ? (
        <LoadingSkeleton rows={6} />
      ) : hasAuthToken && error ? (
        <ErrorState
          title="Unable to load tenant context"
          message={error}
          onRetry={() => void loadOrganizationData(true)}
        />
      ) : hasAuthToken ? (
        <>
          <StatStrip>
            <StatTile
              label="Tenant Scope"
              value={tenantLabel}
              meta={
                jwtClaims?.subject
                  ? sanitizeDisplayText(jwtClaims.subject, 48)
                  : "JWT subject unavailable"
              }
              tone={jwtClaims?.userId !== null ? "info" : "default"}
              icon={<Building2 className="h-3.5 w-3.5" />}
            />
            <StatTile
              label="Session Verification"
              value={
                profileVerified
                  ? "Verified"
                  : profileVerified === false
                    ? "Degraded"
                    : "—"
              }
              meta={
                tokenExpired
                  ? "Token expired locally"
                  : jwtClaims?.role
                    ? `Claim role: ${sanitizeDisplayText(jwtClaims.role, 24)}`
                    : "Checked via /api/v1/users/profile"
              }
              tone={profileVerified && !tokenExpired ? "success" : "warning"}
              icon={<ShieldCheck className="h-3.5 w-3.5" />}
            />
            <StatTile
              label="Tenant Workflows"
              value={summary ? summary.totalWorkflows : "—"}
              meta={
                summary
                  ? `${summary.runningWorkflows} running · ${successRateText} success`
                  : "Summary unavailable"
              }
            />
            <StatTile
              label="Scoped Secrets"
              value={secretsError ? "Unavailable" : secrets.length}
              meta={
                secretsError
                  ? "Secrets endpoint error"
                  : "Encrypted metadata only"
              }
              tone={secretsError ? "warning" : "default"}
              icon={<KeyRound className="h-3.5 w-3.5" />}
            />
          </StatStrip>

          <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[#243656] bg-[#0C1628] px-4 py-3 text-xs">
            <div className="text-[#9FB1CA]">
              Native app connections (GitHub, Slack, Gmail, Sheets, Drive) are managed in{" "}
              <Link href="/integrations" className="font-semibold text-[#F59E3F] hover:underline">
                Integrations Hub
              </Link>
              .
            </div>
            {adminStatus === "verified" && (
              <Link
                href="/admin"
                className="rounded-md border border-[#F59E3F]/40 bg-[#F59E3F]/10 px-3 py-1.5 font-semibold text-[#F59E3F] transition-colors hover:bg-[#F59E3F]/20"
              >
                Open Admin Console
              </Link>
            )}
          </div>

          <div className="grid grid-cols-1 gap-4 lg:grid-cols-12">
            {/* Left Column: Identity & Tenant Activity */}
            <section className="space-y-4 lg:col-span-5">
              <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
                <SectionHeader
                  title="Tenant Identity & Session"
                  subtitle="Claims decoded for display; access enforced server-side"
                />
                <dl className="mt-3 space-y-2.5 text-xs">
                  <div className="flex items-center justify-between gap-3 border-b border-[#243656]/60 pb-2">
                    <dt className="text-[#7489A8]">Subject (Email)</dt>
                    <dd className="truncate font-mono text-[#F1F5FA]">
                      {jwtClaims?.subject
                        ? sanitizeDisplayText(jwtClaims.subject, 64)
                        : "—"}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-3 border-b border-[#243656]/60 pb-2">
                    <dt className="text-[#7489A8]">Tenant / User ID</dt>
                    <dd className="font-mono text-[#F1F5FA]">
                      {jwtClaims?.userId !== null &&
                      jwtClaims?.userId !== undefined
                        ? jwtClaims.userId
                        : "—"}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-3 border-b border-[#243656]/60 pb-2">
                    <dt className="text-[#7489A8]">Backend Admin Gate</dt>
                    <dd>
                      {adminStatus === "verified" ? (
                        <StatusBadge status="COMPLETED" label="ADMIN VERIFIED" />
                      ) : adminStatus === "forbidden" ? (
                        <StatusBadge status="PENDING" label="USER (403 ADMIN)" />
                      ) : (
                        <StatusBadge status="PAUSED" label="UNVERIFIED" />
                      )}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-3 border-b border-[#243656]/60 pb-2">
                    <dt className="text-[#7489A8]">Issuer / Audience</dt>
                    <dd className="truncate font-mono text-[#9FB1CA]">
                      {jwtClaims?.issuer ?? "—"} / {jwtClaims?.audience ?? "—"}
                    </dd>
                  </div>
                  <div className="flex items-center justify-between gap-3">
                    <dt className="text-[#7489A8]">Token Expiry</dt>
                    <dd className="font-mono text-[#9FB1CA]">
                      {jwtClaims?.expiresAtMs
                        ? formatEpochTimestamp(jwtClaims.expiresAtMs)
                        : "—"}
                    </dd>
                  </div>
                </dl>
              </div>

              <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
                <SectionHeader
                  title="Tenant Operational Footprint"
                  subtitle="Scoped workflow totals from orchestrator-service"
                />
                {summary ? (
                  <div className="mt-3 grid grid-cols-2 gap-2.5 text-xs">
                    <div className="rounded-md border border-[#243656] bg-[#12203A] p-2.5">
                      <p className="text-[11px] text-[#7489A8]">Completed</p>
                      <p className="mt-0.5 font-mono text-sm font-semibold text-[#F1F5FA]">
                        {summary.completedWorkflows}
                      </p>
                    </div>
                    <div className="rounded-md border border-[#243656] bg-[#12203A] p-2.5">
                      <p className="text-[11px] text-[#7489A8]">Failed</p>
                      <p className="mt-0.5 font-mono text-sm font-semibold text-[#E4B87A]">
                        {summary.failedWorkflows}
                      </p>
                    </div>
                    <div className="rounded-md border border-[#243656] bg-[#12203A] p-2.5">
                      <p className="text-[11px] text-[#7489A8]">Paused</p>
                      <p className="mt-0.5 font-mono text-sm font-semibold text-[#F1F5FA]">
                        {summary.pausedWorkflows}
                      </p>
                    </div>
                    <div className="rounded-md border border-[#243656] bg-[#12203A] p-2.5">
                      <p className="text-[11px] text-[#7489A8]">Cancelled</p>
                      <p className="mt-0.5 font-mono text-sm font-semibold text-[#F1F5FA]">
                        {summary.cancelledWorkflows}
                      </p>
                    </div>
                  </div>
                ) : (
                  <p className="mt-3 text-xs text-[#7489A8]">
                    Workflow summary metrics are currently unavailable.
                  </p>
                )}
              </div>
            </section>

            {/* Right Column: Tenant-Scoped Secrets Vault */}
            <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4 lg:col-span-7">
              <SectionHeader
                title="Tenant-Scoped Secrets"
                subtitle="Metadata only — secret values are encrypted at rest and never returned"
                count={secretsError ? undefined : secrets.length}
                actions={
                  <Button
                    variant="contained"
                    size="small"
                    startIcon={<Plus className="h-3.5 w-3.5" />}
                    onClick={() => {
                      setSecretFormError(null);
                      setCreateSecretOpen(true);
                    }}
                  >
                    Add Secret
                  </Button>
                }
              />

              {secretBanner && (
                <div className="mt-3 flex items-center justify-between rounded-md border border-[#F59E3F]/45 bg-[#F59E3F]/15 px-3 py-2 text-xs text-[#F1F5FA]">
                  <span>{secretBanner}</span>
                  <button
                    type="button"
                    aria-label="Dismiss secret notice"
                    onClick={() => setSecretBanner(null)}
                    className="text-[#9FB1CA] hover:text-[#F1F5FA]"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                </div>
              )}

              <div className="mt-3 flex flex-wrap items-center gap-2">
                <div className="relative min-w-[180px] flex-1">
                  <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[#7489A8]" />
                  <input
                    type="text"
                    value={secretSearch}
                    onChange={(e) => setSecretSearch(e.target.value)}
                    placeholder="Filter secrets by key or ID…"
                    aria-label="Filter tenant secrets"
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#12203A] pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>
                <select
                  aria-label="Sort tenant secrets"
                  value={secretSort}
                  onChange={(e) =>
                    setSecretSort(e.target.value as SecretSortKey)
                  }
                  className="h-8 rounded-md border border-[#243656] bg-[#12203A] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                >
                  <option value="updated_desc">Updated (newest)</option>
                  <option value="key_asc">Key (A–Z)</option>
                  <option value="key_desc">Key (Z–A)</option>
                </select>
              </div>

              {secretsError ? (
                <div className="mt-3">
                  <ErrorState
                    title="Secrets unavailable"
                    message={secretsError}
                    onRetry={() => void loadOrganizationData(true)}
                  />
                </div>
              ) : visibleSecrets.length === 0 ? (
                <div className="mt-3">
                  <EmptyState
                    title={
                      secrets.length === 0
                        ? "No tenant secrets stored"
                        : "No secrets match your filter"
                    }
                    description={
                      secrets.length === 0
                        ? "Create an encrypted secret to reference it in HTTP workflow tasks."
                        : "Try clearing the search query."
                    }
                  />
                </div>
              ) : (
                <div className="mt-3 overflow-x-auto rounded-md border border-[#243656]">
                  <table className="w-full text-left text-xs">
                    <thead className="border-b border-[#243656] bg-[#12203A] text-[11px] uppercase tracking-wider text-[#7489A8]">
                      <tr>
                        <th className="px-3 py-2 font-medium">Secret Key</th>
                        <th className="px-3 py-2 font-medium">Version</th>
                        <th className="px-3 py-2 font-medium">Updated</th>
                        <th className="px-3 py-2 text-right font-medium">
                          Action
                        </th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-[#243656]/70 bg-[#0C1628]">
                      {visibleSecrets.map((secret) => (
                        <tr
                          key={secret.id}
                          className="transition-colors hover:bg-[#12203A]/70"
                        >
                          <td className="px-3 py-2 font-mono text-[#F1F5FA]">
                            {sanitizeDisplayText(secret.secretKey, 96)}
                          </td>
                          <td className="px-3 py-2 font-mono text-[#9FB1CA]">
                            v{secret.keyVersion}
                          </td>
                          <td className="px-3 py-2 font-mono text-[#7489A8]">
                            {formatEpochTimestamp(
                              Date.parse(secret.updatedAt) || 0,
                            )}
                          </td>
                          <td className="px-3 py-2 text-right">
                            <IconButton
                              size="small"
                              aria-label={`Delete secret ${secret.secretKey}`}
                              onClick={() => setDeleteTarget(secret)}
                            >
                              <Trash2 className="h-3.5 w-3.5 text-[#9FB1CA] hover:text-[#E4B87A]" />
                            </IconButton>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </section>
          </div>

          {/* Section 3: Backend-Verified Admin Identity Governance */}
          <section className="rounded-lg border border-[#243656] bg-[#0C1628] p-4">
            <SectionHeader
              title="Identity & Role Governance (Admin)"
              subtitle="Audited role transitions, token revocation, and RS256 signing key metadata via /api/v1/admin/auth/**"
              actions={
                adminStatus === "verified" ? (
                  <div className="flex flex-wrap items-center gap-2">
                    <Button
                      variant="outlined"
                      size="small"
                      onClick={() => {
                        setRoleFormError(null);
                        setRoleModalOpen(true);
                      }}
                    >
                      Update User Role
                    </Button>
                    <Button
                      variant="outlined"
                      size="small"
                      color="warning"
                      onClick={() => {
                        setRevokeFormError(null);
                        setRevokeModalOpen(true);
                      }}
                    >
                      Revoke User Tokens
                    </Button>
                  </div>
                ) : null
              }
            />

            {adminBanner && (
              <div className="mt-3 flex items-center justify-between rounded-md border border-[#F59E3F]/45 bg-[#F59E3F]/15 px-3 py-2 text-xs text-[#F1F5FA]">
                <span>{adminBanner}</span>
                <button
                  type="button"
                  aria-label="Dismiss admin notice"
                  onClick={() => setAdminBanner(null)}
                  className="text-[#9FB1CA] hover:text-[#F1F5FA]"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
            )}

            {adminStatus !== "verified" ? (
              <div className="mt-3 flex items-start gap-2.5 rounded-md border border-[#243656] bg-[#12203A] p-3 text-xs text-[#9FB1CA]">
                <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-[#D6A35D]" />
                <div>
                  <p className="font-medium text-[#F1F5FA]">
                    Admin role required (verified by backend)
                  </p>
                  <p className="mt-0.5 text-[#9FB1CA]">
                    {adminStatus === "forbidden"
                      ? "Your current account does not hold ADMIN authorization on /api/v1/users/admin (403). Role governance and signing key metadata are restricted to ADMIN operators."
                      : "Admin authorization could not be verified."}
                  </p>
                </div>
              </div>
            ) : (
              <div className="mt-3 space-y-4">
                {signingKeys && (
                  <div className="flex flex-wrap items-center gap-4 rounded-md border border-[#243656] bg-[#12203A] px-3 py-2 text-xs">
                    <div>
                      <span className="text-[#7489A8]">Active RS256 kid: </span>
                      <span className="font-mono text-[#F7B267]">
                        {sanitizeDisplayText(
                          String(signingKeys.activeKid ?? "—"),
                          48,
                        )}
                      </span>
                    </div>
                    <div>
                      <span className="text-[#7489A8]">
                        Verification keys:{" "}
                      </span>
                      <span className="font-mono text-[#F1F5FA]">
                        {Array.isArray(signingKeys.verificationKids)
                          ? signingKeys.verificationKids.length
                          : "—"}
                      </span>
                    </div>
                  </div>
                )}

                <form
                  onSubmit={(e) => void handleLookupRoleAudit(e)}
                  className="flex flex-wrap items-center gap-2"
                >
                  <input
                    type="text"
                    inputMode="numeric"
                    value={lookupUserId}
                    onChange={(e) => setLookupUserId(e.target.value)}
                    placeholder="Lookup role audit by User ID (e.g. 1)…"
                    aria-label="Lookup role audit by User ID"
                    className="h-8 w-64 rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
                  />
                  <Button
                    type="submit"
                    variant="outlined"
                    size="small"
                    disabled={auditLoading}
                  >
                    {auditLoading ? "Loading…" : "Inspect Role Audit"}
                  </Button>
                </form>

                {auditError && (
                  <ErrorState
                    title="Role audit lookup failed"
                    message={auditError}
                  />
                )}

                {inspectedUserId !== null && !auditError && (
                  roleAuditRows.length === 0 ? (
                    <EmptyState
                      title={`No role audit entries for user #${inspectedUserId}`}
                      description="This user has no recorded role transitions in auth_role_audit."
                    />
                  ) : (
                    <div className="overflow-x-auto rounded-md border border-[#243656]">
                      <table className="w-full text-left text-xs">
                        <thead className="border-b border-[#243656] bg-[#12203A] text-[11px] uppercase tracking-wider text-[#7489A8]">
                          <tr>
                            <th className="px-3 py-2 font-medium">Action</th>
                            <th className="px-3 py-2 font-medium">Transition</th>
                            <th className="px-3 py-2 font-medium">Initiated By</th>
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
                                {sanitizeDisplayText(row.previousRole ?? "NONE", 16)} →{" "}
                                {sanitizeDisplayText(row.newRole, 16)}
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
                  )
                )}
              </div>
            )}
          </section>
        </>
      ) : null}

      {/* Add / Update Secret Dialog */}
      <Dialog
        open={createSecretOpen}
        onClose={closeSecretDialog}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleSaveSecret(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Add or Update Tenant Secret
          </h2>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Stored encrypted in{" "}
            <span className="font-mono text-[#F1F5FA]">/api/v1/secrets</span>{" "}
            under your tenant scope.
          </p>
          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="orynx-secret-key"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Secret Key
              </label>
              <input
                id="orynx-secret-key"
                type="text"
                value={newSecretKey}
                onChange={(e) => setNewSecretKey(e.target.value)}
                placeholder="e.g. SLACK_WEBHOOK_TOKEN"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            <div>
              <label
                htmlFor="orynx-secret-value"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Secret Value
              </label>
              <input
                id="orynx-secret-value"
                type="password"
                value={newSecretValue}
                onChange={(e) => setNewSecretValue(e.target.value)}
                placeholder="Enter secret value"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            {secretFormError && (
              <p className="text-xs text-[#E4B87A]">{secretFormError}</p>
            )}
          </div>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={closeSecretDialog}
              disabled={secretSaving}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={secretSaving}
            >
              {secretSaving ? "Saving…" : "Save Secret"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Delete Secret Confirmation Dialog */}
      <Dialog
        open={Boolean(deleteTarget)}
        onClose={() => !deletingSecret && setDeleteTarget(null)}
        maxWidth="xs"
        fullWidth
      >
        <div className="border border-[#243656] bg-[#0C1628] p-5">
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Delete Tenant Secret?
          </h2>
          <p className="mt-1.5 text-xs text-[#9FB1CA]">
            This will permanently delete{" "}
            <span className="font-mono text-[#E4B87A]">
              {deleteTarget
                ? sanitizeDisplayText(deleteTarget.secretKey, 64)
                : ""}
            </span>
            . Workflows referencing this secret key will fail until re-created.
          </p>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={() => setDeleteTarget(null)}
              disabled={deletingSecret}
            >
              Cancel
            </Button>
            <Button
              variant="contained"
              size="small"
              color="error"
              onClick={() => void handleConfirmDeleteSecret()}
              disabled={deletingSecret}
            >
              {deletingSecret ? "Deleting…" : "Confirm Delete"}
            </Button>
          </div>
        </div>
      </Dialog>

      {/* Admin Update Role Dialog */}
      <Dialog
        open={roleModalOpen}
        onClose={() => !roleSubmitting && setRoleModalOpen(false)}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleSubmitRoleUpdate(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Update User Role (Audited)
          </h2>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Updating a role immediately revokes existing tokens for that user.
            Demoting the last ADMIN is blocked by the backend.
          </p>
          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="orynx-role-userid"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Target User ID
              </label>
              <input
                id="orynx-role-userid"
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
                htmlFor="orynx-role-select"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                New Role
              </label>
              <select
                id="orynx-role-select"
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
                  Warning: Demoting your own account will immediately revoke your
                  current session and remove ADMIN access.
                </p>
              )}
            <div>
              <label
                htmlFor="orynx-role-reason"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Audit Reason (Required)
              </label>
              <input
                id="orynx-role-reason"
                type="text"
                value={roleReason}
                onChange={(e) => setRoleReason(e.target.value)}
                placeholder="Reason recorded in auth_role_audit"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            {roleFormError && (
              <p className="text-xs text-[#E4B87A]">{roleFormError}</p>
            )}
          </div>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={() => setRoleModalOpen(false)}
              disabled={roleSubmitting}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              disabled={roleSubmitting}
            >
              {roleSubmitting ? "Updating…" : "Confirm Role Change"}
            </Button>
          </div>
        </form>
      </Dialog>

      {/* Admin Revoke Tokens Dialog */}
      <Dialog
        open={revokeModalOpen}
        onClose={() => !revokeSubmitting && setRevokeModalOpen(false)}
        maxWidth="xs"
        fullWidth
      >
        <form
          onSubmit={(e) => void handleSubmitRevokeTokens(e)}
          className="border border-[#243656] bg-[#0C1628] p-5"
        >
          <h2 className="text-sm font-semibold text-[#F1F5FA]">
            Revoke All User Tokens
          </h2>
          <p className="mt-1 text-xs text-[#9FB1CA]">
            Invalidates all active JWTs issued before now for the target user
            across Redis and PostgreSQL.
          </p>
          <div className="mt-4 space-y-3">
            <div>
              <label
                htmlFor="orynx-revoke-userid"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Target User ID
              </label>
              <input
                id="orynx-revoke-userid"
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
                htmlFor="orynx-revoke-reason"
                className="mb-1 block text-[11px] font-medium text-[#9FB1CA]"
              >
                Reason (Optional)
              </label>
              <input
                id="orynx-revoke-reason"
                type="text"
                value={revokeReason}
                onChange={(e) => setRevokeReason(e.target.value)}
                placeholder="e.g. Compromised session"
                className="h-9 w-full rounded-md border border-[#243656] bg-[#12203A] px-3 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
              />
            </div>
            {revokeFormError && (
              <p className="text-xs text-[#E4B87A]">{revokeFormError}</p>
            )}
          </div>
          <div className="mt-5 flex justify-end gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={() => setRevokeModalOpen(false)}
              disabled={revokeSubmitting}
            >
              Cancel
            </Button>
            <Button
              type="submit"
              variant="contained"
              size="small"
              color="error"
              disabled={revokeSubmitting}
            >
              {revokeSubmitting ? "Revoking…" : "Confirm Revocation"}
            </Button>
          </div>
        </form>
      </Dialog>
    </div>
  );
}
