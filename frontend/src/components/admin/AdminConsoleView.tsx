"use client";

import Button from "@mui/material/Button";
import Dialog from "@mui/material/Dialog";
import {
  KeyRound,
  RefreshCw,
  Search,
  ShieldAlert,
  ShieldCheck,
  UserCheck,
  Users,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useState, useSyncExternalStore } from "react";

import {
  AnimatedList,
  CountUp,
  PillNav,
  SpotlightCard,
} from "@/components/reactbits";
import { PageHeader } from "@/components/ui/PageHeader";
import {
  EmptyState,
  ErrorState,
  LoadingSkeleton,
} from "@/components/ui/StateViews";
import { StatusBadge } from "@/components/ui/StatusBadge";
import {
  AUTH_CHANGED_EVENT,
  decodeJwtProfile,
  getActiveAuthToken,
  getStoredAuthToken,
} from "@/lib/auth/session";
import {
  getAdminAuthSummary,
  getAdminRoleAudits,
  getAdminUsers,
  getSigningKeyMetadata,
  revokeUserTokens,
  rotateSigningKey,
  updateUserRole,
  type AdminAuthSummary,
  type AdminUserSummary,
} from "@/services/api";
import type { AuthRoleAudit, SigningKeyMetadata } from "@/types/organization";
import { extractHttpStatus } from "@/utils/organizationHelpers";

type AdminTab = "users" | "keys" | "audits";

export default function AdminConsoleView() {
  const token = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getActiveAuthToken(getStoredAuthToken()) ?? "",
    () => "",
  );
  const profile = decodeJwtProfile(token || null);
  const isAdmin = profile?.role?.toUpperCase() === "ADMIN";

  const [tab, setTab] = useState<AdminTab>("users");
  const [summary, setSummary] = useState<AdminAuthSummary | null>(null);
  const [users, setUsers] = useState<AdminUserSummary[]>([]);
  const [search, setSearch] = useState("");
  const [keys, setKeys] = useState<SigningKeyMetadata | null>(null);
  const [audits, setAudits] = useState<AuthRoleAudit[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [forbidden, setForbidden] = useState(false);
  const [banner, setBanner] = useState<string | null>(null);

  const [roleTarget, setRoleTarget] = useState<AdminUserSummary | null>(null);
  const [newRole, setNewRole] = useState<"USER" | "ADMIN">("USER");
  const [roleReason, setRoleReason] = useState("");
  const [saving, setSaving] = useState(false);

  const loadAll = useCallback(async () => {
    if (!token) {
      setLoading(false);
      return;
    }
    setLoading(true);
    setError(null);
    setForbidden(false);
    try {
      const [sumRes, usersRes, keysRes, auditsRes] = await Promise.all([
        getAdminAuthSummary(token),
        getAdminUsers({ search: search.trim() || undefined, page: 0, size: 50 }, token),
        getSigningKeyMetadata(token),
        getAdminRoleAudits(token),
      ]);
      setSummary(sumRes);
      setUsers(usersRes.content);
      setKeys(keysRes);
      setAudits(auditsRes);
    } catch (err) {
      const code = extractHttpStatus(err);
      if (code === 403 || code === 401) {
        setForbidden(true);
      } else {
        setError(err instanceof Error ? err.message : "Failed to load admin console");
      }
    } finally {
      setLoading(false);
    }
  }, [search, token]);

  useEffect(() => {
    if (!isAdmin) return;
    const timer = window.setTimeout(() => {
      void loadAll();
    }, 0);
    return () => window.clearTimeout(timer);
  }, [isAdmin, loadAll]);

  const handleRoleChange = async () => {
    if (!roleTarget || !token || roleReason.trim().length < 3) return;
    setSaving(true);
    setError(null);
    try {
      await updateUserRole(roleTarget.id, { role: newRole, reason: roleReason.trim() }, token);
      setBanner(`Updated user #${roleTarget.id} (${roleTarget.email}) to ${newRole}.`);
      setRoleTarget(null);
      setRoleReason("");
      await loadAll();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Role update failed");
    } finally {
      setSaving(false);
    }
  };

  const handleRevoke = async (user: AdminUserSummary) => {
    if (!token) return;
    setSaving(true);
    setError(null);
    try {
      const res = await revokeUserTokens(user.id, "Admin console token revocation", token);
      setBanner(`Revoked active tokens for ${user.email} (valid after ${res.tokensValidAfter}).`);
      await loadAll();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Token revocation failed");
    } finally {
      setSaving(false);
    }
  };

  const handleRotateKey = async () => {
    if (!token) return;
    setSaving(true);
    setError(null);
    try {
      const updated = await rotateSigningKey(undefined, token);
      setKeys(updated);
      setBanner(`Rotated active RS256 signing key to ${updated.activeKid ?? "new key"}.`);
      await loadAll();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Key rotation failed");
    } finally {
      setSaving(false);
    }
  };

  if (forbidden || !isAdmin) {
    return (
      <div className="mx-auto max-w-2xl py-16">
        <SpotlightCard className="p-8 text-center">
          <ShieldAlert className="mx-auto h-10 w-10 text-[#F59E3F]" />
          <h1 className="mt-4 text-lg font-semibold text-[#F1F5FA]">
            Administrator Access Required
          </h1>
          <p className="mt-2 text-xs text-[#9FB1CA]">
            This console is restricted to platform administrators (`ROLE_ADMIN`). Normal user sessions are rejected server-side with HTTP 403.
          </p>
          <div className="mt-6 flex justify-center gap-3">
            <Link
              href="/workspace"
              className="rounded-lg bg-[#F59E3F] px-4 py-2 text-xs font-semibold text-[#070E1B] hover:bg-[#FFA94D]"
            >
              Return to Workspace
            </Link>
          </div>
        </SpotlightCard>
      </div>
    );
  }

  return (
    <div className="space-y-5">
      <PageHeader
        title="Platform Admin Console"
        subtitle="Server-enforced identity governance, RS256 signing keys, and immutable role audit trail"
        actions={
          <Button
            variant="outlined"
            size="small"
            onClick={() => void loadAll()}
            disabled={loading}
            startIcon={<RefreshCw className={`h-3.5 w-3.5 ${loading ? "animate-spin" : ""}`} />}
          >
            Refresh
          </Button>
        }
      />

      {banner && (
        <div className="flex items-center justify-between rounded-lg border border-emerald-500/35 bg-emerald-500/10 px-4 py-2.5 text-xs text-emerald-200">
          <span>{banner}</span>
          <button type="button" onClick={() => setBanner(null)} className="text-emerald-300 hover:underline">
            Dismiss
          </button>
        </div>
      )}

      {error && <ErrorState message={error} onRetry={() => void loadAll()} />}

      {loading && !summary ? (
        <LoadingSkeleton rows={5} />
      ) : (
        <>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <SpotlightCard className="p-4">
              <div className="flex items-center justify-between text-[11px] uppercase tracking-wider text-[#9FB1CA]">
                <span>Total Accounts</span>
                <Users className="h-4 w-4 text-[#F59E3F]" />
              </div>
              <p className="mt-2 font-mono text-2xl font-semibold text-[#F1F5FA]">
                <CountUp to={summary?.totalUsers ?? 0} />
              </p>
            </SpotlightCard>
            <SpotlightCard className="p-4">
              <div className="flex items-center justify-between text-[11px] uppercase tracking-wider text-[#9FB1CA]">
                <span>Administrators</span>
                <ShieldCheck className="h-4 w-4 text-[#56CFA0]" />
              </div>
              <p className="mt-2 font-mono text-2xl font-semibold text-[#56CFA0]">
                <CountUp to={summary?.adminCount ?? 0} />
              </p>
            </SpotlightCard>
            <SpotlightCard className="p-4">
              <div className="flex items-center justify-between text-[11px] uppercase tracking-wider text-[#9FB1CA]">
                <span>Active Signing Keys</span>
                <KeyRound className="h-4 w-4 text-[#7AA8F0]" />
              </div>
              <p className="mt-2 font-mono text-2xl font-semibold text-[#F1F5FA]">
                <CountUp to={summary?.keyCount ?? 0} />
              </p>
              <p className="mt-1 truncate font-mono text-[11px] text-[#7489A8]">
                kid: {summary?.activeKeyId ?? "—"}
              </p>
            </SpotlightCard>
            <SpotlightCard className="p-4">
              <div className="flex items-center justify-between text-[11px] uppercase tracking-wider text-[#9FB1CA]">
                <span>Audit Events</span>
                <UserCheck className="h-4 w-4 text-[#F59E3F]" />
              </div>
              <p className="mt-2 font-mono text-2xl font-semibold text-[#F1F5FA]">
                <CountUp to={summary?.recentAuditCount ?? 0} />
              </p>
            </SpotlightCard>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3">
            <PillNav
              activeId={tab}
              onChange={setTab}
              items={[
                { id: "users", label: "Users & Roles", count: users.length },
                { id: "keys", label: "Signing Keys", count: keys?.verificationKids?.length ?? 0 },
                { id: "audits", label: "Role Audit Log", count: audits.length },
              ]}
            />
            {tab === "users" && (
              <div className="relative w-full sm:w-64">
                <Search className="pointer-events-none absolute left-3 top-2.5 h-3.5 w-3.5 text-[#7489A8]" />
                <input
                  type="search"
                  value={search}
                  onChange={(e) => setSearch(e.target.value)}
                  placeholder="Filter by email..."
                  aria-label="Filter users by email"
                  className="w-full rounded-lg border border-[#243656] bg-[#0C1628] py-1.5 pl-8 pr-3 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
                />
              </div>
            )}
          </div>

          {tab === "users" && (
            <div className="overflow-x-auto rounded-xl border border-[#243656] bg-[#0C1628]">
              {users.length === 0 ? (
                <EmptyState title="No users matched" description="Adjust the email filter or refresh." />
              ) : (
                <table className="w-full text-left text-xs">
                  <thead className="border-b border-[#243656] bg-[#12203A]/70 text-[11px] uppercase tracking-wider text-[#9FB1CA]">
                    <tr>
                      <th className="px-4 py-2.5">ID</th>
                      <th className="px-4 py-2.5">Email</th>
                      <th className="px-4 py-2.5">Role</th>
                      <th className="px-4 py-2.5">Status</th>
                      <th className="px-4 py-2.5 text-right">Actions</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-[#243656]/60">
                    {users.map((u) => (
                      <tr key={u.id} className="hover:bg-[#12203A]/40">
                        <td className="px-4 py-2.5 font-mono text-[#9FB1CA]">#{u.id}</td>
                        <td className="px-4 py-2.5 font-medium text-[#F1F5FA]">{u.email}</td>
                        <td className="px-4 py-2.5">
                          <StatusBadge
                            status={u.role}
                            tone={u.role === "ADMIN" ? "warning" : "info"}
                          />
                        </td>
                        <td className="px-4 py-2.5">
                          <StatusBadge
                            status={u.enabled ? "ACTIVE" : "DISABLED"}
                            tone={u.enabled ? "success" : "error"}
                          />
                        </td>
                        <td className="px-4 py-2.5 text-right">
                          <div className="inline-flex gap-2">
                            <Button
                              size="small"
                              variant="outlined"
                              onClick={() => {
                                setRoleTarget(u);
                                setNewRole(u.role === "ADMIN" ? "USER" : "ADMIN");
                                setRoleReason("");
                              }}
                            >
                              {u.role === "ADMIN" ? "Demote" : "Promote"}
                            </Button>
                            <Button
                              size="small"
                              variant="outlined"
                              color="warning"
                              disabled={saving}
                              onClick={() => void handleRevoke(u)}
                            >
                              Revoke JWTs
                            </Button>
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </div>
          )}

          {tab === "keys" && (
            <SpotlightCard className="p-5">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div>
                  <h2 className="text-sm font-semibold text-[#F1F5FA]">RS256 JWKS Keyring</h2>
                  <p className="text-xs text-[#9FB1CA]">
                    Active key: <span className="font-mono text-[#F59E3F]">{keys?.activeKid ?? summary?.activeKeyId ?? "—"}</span>
                  </p>
                </div>
                <Button
                  size="small"
                  variant="contained"
                  disabled={saving}
                  onClick={() => void handleRotateKey()}
                >
                  Rotate Signing Key
                </Button>
              </div>
              <div className="mt-4 space-y-2">
                {(keys?.verificationKids ?? []).map((kid) => (
                  <div
                    key={kid}
                    className="flex items-center justify-between rounded-lg border border-[#243656] bg-[#12203A]/60 px-3.5 py-2.5 text-xs"
                  >
                    <span className="font-mono text-[#F1F5FA]">{kid}</span>
                    <StatusBadge
                      status={kid === keys?.activeKid ? "ACTIVE" : "VERIFICATION"}
                      tone={kid === keys?.activeKid ? "success" : "info"}
                    />
                  </div>
                ))}
              </div>
            </SpotlightCard>
          )}

          {tab === "audits" && (
            <div className="rounded-xl border border-[#243656] bg-[#0C1628] p-4">
              {audits.length === 0 ? (
                <EmptyState title="No audit events" description="Role changes and bootstrap events appear here." />
              ) : (
                <AnimatedList>
                  {audits.map((a) => (
                    <div
                      key={a.id}
                      className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[#243656] bg-[#12203A]/50 px-3.5 py-2.5 text-xs"
                    >
                      <div>
                        <span className="font-semibold text-[#F1F5FA]">{a.action}</span>
                        <span className="mx-2 text-[#7489A8]">•</span>
                        <span className="text-[#9FB1CA]">{a.targetEmail}</span>
                        <span className="ml-2 font-mono text-[11px] text-[#F59E3F]">
                          {a.previousRole} → {a.newRole}
                        </span>
                      </div>
                      <div className="text-[11px] text-[#7489A8]">
                        {a.initiatedBy} • {a.reason}
                      </div>
                    </div>
                  ))}
                </AnimatedList>
              )}
            </div>
          )}
        </>
      )}

      <Dialog open={Boolean(roleTarget)} onClose={() => !saving && setRoleTarget(null)} maxWidth="xs" fullWidth>
        <div className="space-y-4 bg-[#0C1628] p-5 text-[#F1F5FA]">
          <h3 className="text-sm font-semibold">
            Confirm Role Change: {roleTarget?.email}
          </h3>
          <p className="text-xs text-[#9FB1CA]">
            Transitioning role to <span className="font-mono text-[#F59E3F]">{newRole}</span>. Active tokens for this user will be revoked immediately.
          </p>
          <input
            type="text"
            value={roleReason}
            onChange={(e) => setRoleReason(e.target.value)}
            placeholder="Audit reason (required, min 3 chars)"
            className="w-full rounded-lg border border-[#243656] bg-[#070E1B] px-3 py-2 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
          />
          <div className="flex justify-end gap-2">
            <Button size="small" variant="outlined" disabled={saving} onClick={() => setRoleTarget(null)}>
              Cancel
            </Button>
            <Button
              size="small"
              variant="contained"
              disabled={saving || roleReason.trim().length < 3}
              onClick={() => void handleRoleChange()}
            >
              Confirm
            </Button>
          </div>
        </div>
      </Dialog>
    </div>
  );
}
