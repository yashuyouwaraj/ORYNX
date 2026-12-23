"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  Bot,
  CheckCircle2,
  Edit3,
  Plus,
  Power,
  RefreshCw,
  ShieldCheck,
  Trash2,
  X,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { EmptyState } from "@/components/ui/StateViews";
import MissionOrganizationPanel from "@/components/agents/MissionOrganizationPanel";
import {
  validateCreateAgentForm,
  validateUpdateAgentForm,
} from "@/lib/agents/helpers";
import { AUTH_CHANGED_EVENT, getStoredAuthToken } from "@/lib/auth/session";
import {
  createAgent,
  deleteAgent,
  getAgentsPage,
  updateAgent,
} from "@/services/api";
import type { Agent, AgentStatus } from "@/types/agent";
import { extractHttpStatus } from "@/utils/organizationHelpers";

function statusBadgeClass(status: AgentStatus): string {
  return status === "ACTIVE"
    ? "border-emerald-500/40 bg-emerald-500/12 text-emerald-300"
    : "border-zinc-500/40 bg-zinc-500/12 text-zinc-300";
}

function formatTs(ts?: number | null): string {
  if (!ts) return "—";
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return String(ts);
  }
}

export default function AgentRegistryView() {
  const authToken = useSyncExternalStore(
    (onStoreChange) => {
      window.addEventListener("storage", onStoreChange);
      window.addEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      return () => {
        window.removeEventListener("storage", onStoreChange);
        window.removeEventListener(AUTH_CHANGED_EVENT, onStoreChange);
      };
    },
    () => getStoredAuthToken() ?? "",
    () => "",
  );

  const [agents, setAgents] = useState<Agent[]>([]);
  const [statusFilter, setStatusFilter] = useState<"ALL" | AgentStatus>("ALL");
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [refreshNonce, setRefreshNonce] = useState(0);

  // Create form state
  const [showCreateForm, setShowCreateForm] = useState(false);
  const [agentKey, setAgentKey] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [role, setRole] = useState("");
  const [allowedCapsText, setAllowedCapsText] = useState("");
  const [metadataText, setMetadataText] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Edit form state
  const [editing, setEditing] = useState(false);
  const [editDisplayName, setEditDisplayName] = useState("");
  const [editRole, setEditRole] = useState("");
  const [editStatus, setEditStatus] = useState<AgentStatus>("ACTIVE");
  const [editCapsText, setEditCapsText] = useState("");
  const [editMetadataText, setEditMetadataText] = useState("");

  // Action feedback
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);

  const refreshAgents = useCallback(() => {
    setRefreshNonce((n) => n + 1);
  }, []);

  useEffect(() => {
    if (!authToken) return;
    let cancelled = false;
    Promise.resolve()
      .then(() => {
        if (!cancelled) {
          setLoading(true);
          setLoadError(null);
        }
        return getAgentsPage(
          {
            status: statusFilter === "ALL" ? undefined : statusFilter,
            page,
            size: 20,
          },
          authToken,
        );
      })
      .then((res) => {
        if (cancelled) return;
        setAgents(res.content);
        setTotalPages(res.totalPages ?? 0);
        setSelectedId((prev) => {
          if (prev !== null && res.content.some((a) => a.id === prev)) {
            return prev;
          }
          return res.content[0]?.id ?? null;
        });
      })
      .catch((err) => {
        if (cancelled) return;
        const status = extractHttpStatus(err);
        if (status === 401) {
          setLoadError("Your session has expired. Please sign in again.");
        } else {
          setLoadError(
            err instanceof Error ? err.message : "Failed to load agents.",
          );
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, statusFilter, page, refreshNonce]);

  const selectedAgent = useMemo(
    () => agents.find((a) => a.id === selectedId) ?? null,
    [agents, selectedId],
  );

  const startEditing = (agent: Agent) => {
    setEditDisplayName(agent.displayName);
    setEditRole(agent.role);
    setEditStatus(agent.status);
    setEditCapsText((agent.allowedCapabilities ?? []).join(", "));
    setEditMetadataText(
      agent.metadata ? JSON.stringify(agent.metadata, null, 2) : "",
    );
    setEditing(true);
    setActionError(null);
    setActionSuccess(null);
  };

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setFormError(null);
    setActionError(null);
    setActionSuccess(null);

    const validated = validateCreateAgentForm({
      agentKey,
      displayName,
      role,
      allowedCapabilitiesText: allowedCapsText,
      metadataText,
    });
    if (!validated.ok) {
      setFormError(validated.error);
      return;
    }

    setSubmitting(true);
    try {
      const created = await createAgent(validated.payload, authToken);
      setShowCreateForm(false);
      setAgentKey("");
      setDisplayName("");
      setRole("");
      setAllowedCapsText("");
      setMetadataText("");
      setSelectedId(created.id);
      setActionSuccess(`Registered agent '${created.agentKey}'.`);
      refreshAgents();
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 409) {
        setFormError("An agent with this key already exists in your tenant.");
      } else {
        setFormError(
          err instanceof Error ? err.message : "Failed to register agent.",
        );
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleUpdate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!selectedAgent) return;
    setActionError(null);
    setActionSuccess(null);

    const validated = validateUpdateAgentForm({
      displayName: editDisplayName,
      role: editRole,
      status: editStatus,
      allowedCapabilitiesText: editCapsText,
      metadataText: editMetadataText,
    });
    if (!validated.ok) {
      setActionError(validated.error);
      return;
    }

    setSubmitting(true);
    try {
      const updated = await updateAgent(
        selectedAgent.id,
        validated.payload,
        authToken,
      );
      setEditing(false);
      setActionSuccess(`Updated agent '${updated.agentKey}'.`);
      refreshAgents();
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to update agent.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleToggleStatus = async (agent: Agent) => {
    setActionError(null);
    setActionSuccess(null);
    const nextStatus: AgentStatus =
      agent.status === "ACTIVE" ? "DISABLED" : "ACTIVE";
    try {
      await updateAgent(agent.id, { status: nextStatus }, authToken);
      setActionSuccess(`Agent '${agent.agentKey}' marked ${nextStatus}.`);
      refreshAgents();
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to change agent status.",
      );
    }
  };

  const handleDelete = async (agent: Agent) => {
    setActionError(null);
    setActionSuccess(null);
    try {
      await deleteAgent(agent.id, authToken);
      setEditing(false);
      setActionSuccess(`Deleted agent '${agent.agentKey}'.`);
      refreshAgents();
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 409) {
        setActionError(
          `Agent '${agent.agentKey}' is referenced by existing workflow tasks. Disable it instead.`,
        );
      } else {
        setActionError(
          err instanceof Error ? err.message : "Failed to delete agent.",
        );
      }
    }
  };

  if (!authToken) {
    return (
      <div className="mx-auto max-w-6xl space-y-6 p-6">
        <PageHeader
          title="Agent Registry"
          subtitle="Tenant-scoped autonomous agent identities, capability allowlists, and lifecycle status."
        />
        <EmptyState
          icon={<Bot className="h-6 w-6 text-[#9FB1CA]" />}
          title="Sign in required"
          description="Authenticate to view and manage your tenant's registered agents."
          action={
            <Link
              href="/login"
              className="inline-flex items-center rounded-md border border-[#F59E3F] bg-[#F59E3F]/15 px-3 py-1.5 text-xs font-medium text-[#F7B267] hover:bg-[#F59E3F]/25"
            >
              Sign in
            </Link>
          }
        />
      </div>
    );
  }

  return (
    <div className="mx-auto max-w-7xl space-y-6 p-6">
      <PageHeader
        title="Agent Registry"
        subtitle="Manage tenant-scoped agent identities, roles, capability allowlists, and active/disabled lifecycle."
        actions={
          <div className="flex items-center gap-2">
            <Button
              size="small"
              variant="outlined"
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
              onClick={refreshAgents}
              disabled={loading}
            >
              Refresh
            </Button>
            <Button
              size="small"
              variant="contained"
              startIcon={
                showCreateForm ? (
                  <X className="h-3.5 w-3.5" />
                ) : (
                  <Plus className="h-3.5 w-3.5" />
                )
              }
              onClick={() => {
                setShowCreateForm((v) => !v);
                setFormError(null);
              }}
            >
              {showCreateForm ? "Cancel" : "Register Agent"}
            </Button>
          </div>
        }
      />

      <MissionOrganizationPanel
        authToken={authToken}
        onProvisioned={refreshAgents}
      />

      {actionSuccess && (
        <div className="flex items-center justify-between rounded-md border border-emerald-500/35 bg-emerald-500/10 px-4 py-2.5 text-xs text-emerald-300">
          <span className="flex items-center gap-2">
            <CheckCircle2 className="h-4 w-4 shrink-0" />
            {actionSuccess}
          </span>
          <button
            type="button"
            onClick={() => setActionSuccess(null)}
            className="text-emerald-200/70 hover:text-emerald-200"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {(loadError || actionError) && (
        <div className="flex items-center justify-between rounded-md border border-rose-500/35 bg-rose-500/10 px-4 py-2.5 text-xs text-rose-300">
          <span className="flex items-center gap-2">
            <AlertCircle className="h-4 w-4 shrink-0" />
            {loadError ?? actionError}
          </span>
          <button
            type="button"
            onClick={() => {
              setLoadError(null);
              setActionError(null);
            }}
            className="text-rose-200/70 hover:text-rose-200"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {showCreateForm && (
        <form
          onSubmit={handleCreate}
          className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-5"
        >
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold text-[#F1F5FA]">
              Register New Agent
            </h2>
            <span className="font-mono text-[11px] text-[#9FB1CA]">
              POST /api/v1/agents
            </span>
          </div>

          {formError && (
            <div className="rounded border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-300">
              {formError}
            </div>
          )}

          <div className="grid grid-cols-1 gap-4 md:grid-cols-3">
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Agent Key *
              </label>
              <input
                type="text"
                value={agentKey}
                onChange={(e) => setAgentKey(e.target.value)}
                placeholder="research-agent-1"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                required
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Display Name *
              </label>
              <input
                type="text"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                placeholder="Research Analyst"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                required
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Role *
              </label>
              <input
                type="text"
                value={role}
                onChange={(e) => setRole(e.target.value)}
                placeholder="RESEARCHER"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                required
              />
            </div>
          </div>

          <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Allowed Capabilities (comma-separated active capability keys)
              </label>
              <input
                type="text"
                value={allowedCapsText}
                onChange={(e) => setAllowedCapsText(e.target.value)}
                placeholder="cap.http.fetch, cap.transform"
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
            <div>
              <label className="mb-1 block text-xs text-[#9FB1CA]">
                Metadata JSON (optional, no secrets)
              </label>
              <textarea
                rows={2}
                value={metadataText}
                onChange={(e) => setMetadataText(e.target.value)}
                placeholder='{"team": "platform", "tier": "primary"}'
                className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
              />
            </div>
          </div>

          <div className="flex justify-end gap-2">
            <Button
              size="small"
              variant="outlined"
              onClick={() => setShowCreateForm(false)}
            >
              Cancel
            </Button>
            <Button
              size="small"
              type="submit"
              variant="contained"
              disabled={submitting}
            >
              {submitting ? "Registering..." : "Create Agent"}
            </Button>
          </div>
        </form>
      )}

      {/* Filter Bar */}
      <div className="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-[#243656] bg-[#0C1628] px-4 py-2.5">
        <div className="flex items-center gap-2">
          <span className="text-xs text-[#9FB1CA]">Status:</span>
          {(["ALL", "ACTIVE", "DISABLED"] as const).map((st) => (
            <button
              key={st}
              type="button"
              onClick={() => {
                setStatusFilter(st);
                setPage(0);
              }}
              className={`rounded px-2.5 py-1 text-xs font-medium transition ${
                statusFilter === st
                  ? "border border-[#F59E3F]/60 bg-[#F59E3F]/20 text-[#F7B267]"
                  : "border border-transparent text-[#9FB1CA] hover:bg-[#1F242B] hover:text-[#F1F5FA]"
              }`}
            >
              {st}
            </button>
          ))}
        </div>
        <span className="font-mono text-xs text-[#9FB1CA]">
          {loading ? "Loading..." : `${agents.length} agent(s) on page ${page + 1}`}
        </span>
      </div>

      {/* Master-Detail Content */}
      {loading && agents.length === 0 ? (
        <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-8 text-center text-xs text-[#9FB1CA]">
          Loading registered agents...
        </div>
      ) : agents.length === 0 ? (
        <EmptyState
          icon={<Bot className="h-6 w-6 text-[#9FB1CA]" />}
          title="No agents registered"
          description={
            statusFilter === "ALL"
              ? "Register your first tenant-scoped agent to assign tasks and enable durable handoffs."
              : `No agents match status '${statusFilter}'.`
          }
          action={
            <Button
              size="small"
              variant="contained"
              startIcon={<Plus className="h-3.5 w-3.5" />}
              onClick={() => setShowCreateForm(true)}
            >
              Register Agent
            </Button>
          }
        />
      ) : (
        <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
          {/* Left: Agent List */}
          <div className="space-y-2 lg:col-span-5">
            {agents.map((agent) => {
              const selected = agent.id === selectedId;
              return (
                <button
                  key={agent.id}
                  type="button"
                  onClick={() => {
                    setSelectedId(agent.id);
                    setEditing(false);
                  }}
                  className={`w-full rounded-lg border p-3.5 text-left transition ${
                    selected
                      ? "border-[#F59E3F] bg-[#1B2228]"
                      : "border-[#243656] bg-[#0C1628] hover:border-[#444C56] hover:bg-[#1B2026]"
                  }`}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0">
                      <div className="truncate text-sm font-medium text-[#F1F5FA]">
                        {agent.displayName}
                      </div>
                      <div className="mt-0.5 truncate font-mono text-xs text-[#9FB1CA]">
                        {agent.agentKey}
                      </div>
                    </div>
                    <span
                      className={`shrink-0 rounded border px-2 py-0.5 font-mono text-[10px] font-semibold ${statusBadgeClass(agent.status)}`}
                    >
                      {agent.status}
                    </span>
                  </div>
                  <div className="mt-2 flex flex-wrap items-center gap-2 text-[11px] text-[#9FB1CA]">
                    <span className="rounded bg-[#0F1317] px-1.5 py-0.5 font-mono text-[#C9D1D9]">
                      {agent.role}
                    </span>
                    <span>
                      {agent.allowedCapabilities?.length
                        ? `${agent.allowedCapabilities.length} capability allowlist`
                        : "Unrestricted capabilities"}
                    </span>
                  </div>
                </button>
              );
            })}

            {totalPages > 1 && (
              <div className="flex items-center justify-between pt-2 text-xs text-[#9FB1CA]">
                <Button
                  size="small"
                  variant="outlined"
                  disabled={page === 0}
                  onClick={() => setPage((p) => Math.max(0, p - 1))}
                >
                  Previous
                </Button>
                <span>
                  Page {page + 1} of {totalPages}
                </span>
                <Button
                  size="small"
                  variant="outlined"
                  disabled={page + 1 >= totalPages}
                  onClick={() => setPage((p) => p + 1)}
                >
                  Next
                </Button>
              </div>
            )}
          </div>

          {/* Right: Agent Detail */}
          <div className="lg:col-span-7">
            {selectedAgent ? (
              <div className="space-y-5 rounded-lg border border-[#243656] bg-[#0C1628] p-5">
                <div className="flex flex-wrap items-start justify-between gap-3 border-b border-[#243656] pb-4">
                  <div>
                    <div className="flex items-center gap-2">
                      <h3 className="text-base font-semibold text-[#F1F5FA]">
                        {selectedAgent.displayName}
                      </h3>
                      <span
                        className={`rounded border px-2 py-0.5 font-mono text-[10px] font-semibold ${statusBadgeClass(selectedAgent.status)}`}
                      >
                        {selectedAgent.status}
                      </span>
                    </div>
                    <p className="mt-1 font-mono text-xs text-[#9FB1CA]">
                      key: {selectedAgent.agentKey} · id: #{selectedAgent.id}
                    </p>
                  </div>
                  <div className="flex flex-wrap items-center gap-2">
                    <Button
                      size="small"
                      variant="outlined"
                      startIcon={<Edit3 className="h-3.5 w-3.5" />}
                      onClick={() =>
                        editing
                          ? setEditing(false)
                          : startEditing(selectedAgent)
                      }
                    >
                      {editing ? "Close Edit" : "Edit"}
                    </Button>
                    <Button
                      size="small"
                      variant="outlined"
                      startIcon={<Power className="h-3.5 w-3.5" />}
                      onClick={() => handleToggleStatus(selectedAgent)}
                    >
                      {selectedAgent.status === "ACTIVE" ? "Disable" : "Enable"}
                    </Button>
                    <Button
                      size="small"
                      color="error"
                      variant="outlined"
                      startIcon={<Trash2 className="h-3.5 w-3.5" />}
                      onClick={() => handleDelete(selectedAgent)}
                    >
                      Delete
                    </Button>
                  </div>
                </div>

                {editing ? (
                  <form onSubmit={handleUpdate} className="space-y-4">
                    <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
                      <div>
                        <label className="mb-1 block text-xs text-[#9FB1CA]">
                          Display Name *
                        </label>
                        <input
                          type="text"
                          value={editDisplayName}
                          onChange={(e) => setEditDisplayName(e.target.value)}
                          className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                          required
                        />
                      </div>
                      <div>
                        <label className="mb-1 block text-xs text-[#9FB1CA]">
                          Role *
                        </label>
                        <input
                          type="text"
                          value={editRole}
                          onChange={(e) => setEditRole(e.target.value)}
                          className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                          required
                        />
                      </div>
                      <div>
                        <label className="mb-1 block text-xs text-[#9FB1CA]">
                          Status
                        </label>
                        <select
                          value={editStatus}
                          onChange={(e) =>
                            setEditStatus(e.target.value as AgentStatus)
                          }
                          className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                        >
                          <option value="ACTIVE">ACTIVE</option>
                          <option value="DISABLED">DISABLED</option>
                        </select>
                      </div>
                    </div>

                    <div>
                      <label className="mb-1 block text-xs text-[#9FB1CA]">
                        Allowed Capabilities (comma-separated, leave blank for unrestricted)
                      </label>
                      <input
                        type="text"
                        value={editCapsText}
                        onChange={(e) => setEditCapsText(e.target.value)}
                        className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                      />
                    </div>

                    <div>
                      <label className="mb-1 block text-xs text-[#9FB1CA]">
                        Metadata JSON
                      </label>
                      <textarea
                        rows={4}
                        value={editMetadataText}
                        onChange={(e) => setEditMetadataText(e.target.value)}
                        className="w-full rounded border border-[#243656] bg-[#0F1317] px-3 py-1.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F7B267] focus:outline-none"
                      />
                    </div>

                    <div className="flex justify-end gap-2">
                      <Button
                        size="small"
                        variant="outlined"
                        onClick={() => setEditing(false)}
                      >
                        Cancel
                      </Button>
                      <Button
                        size="small"
                        type="submit"
                        variant="contained"
                        disabled={submitting}
                      >
                        {submitting ? "Saving..." : "Save Changes"}
                      </Button>
                    </div>
                  </form>
                ) : (
                  <>
                    <div className="grid grid-cols-2 gap-4 text-xs">
                      <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                        <div className="text-[#9FB1CA]">Role</div>
                        <div className="mt-1 font-mono text-[#F1F5FA]">
                          {selectedAgent.role}
                        </div>
                      </div>
                      <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                        <div className="text-[#9FB1CA]">Updated</div>
                        <div className="mt-1 font-mono text-[#F1F5FA]">
                          {formatTs(selectedAgent.updatedAt)}
                        </div>
                      </div>
                      <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                        <div className="text-[#9FB1CA]">Created</div>
                        <div className="mt-1 font-mono text-[#F1F5FA]">
                          {formatTs(selectedAgent.createdAt)}
                        </div>
                      </div>
                      <div className="rounded border border-[#243656] bg-[#0F1317] p-3">
                        <div className="text-[#9FB1CA]">Tenant Scope</div>
                        <div className="mt-1 flex items-center gap-1.5 text-[#F7B267]">
                          <ShieldCheck className="h-3.5 w-3.5" />
                          Verified JWT owner
                        </div>
                      </div>
                    </div>

                    <div>
                      <h4 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[#9FB1CA]">
                        Allowed Capabilities
                      </h4>
                      {selectedAgent.allowedCapabilities?.length ? (
                        <div className="flex flex-wrap gap-1.5">
                          {selectedAgent.allowedCapabilities.map((cap) => (
                            <span
                              key={cap}
                              className="rounded border border-[#F59E3F]/40 bg-[#F59E3F]/10 px-2 py-0.5 font-mono text-xs text-[#F7B267]"
                            >
                              {cap}
                            </span>
                          ))}
                        </div>
                      ) : (
                        <p className="text-xs text-[#9FB1CA]">
                          No capability restriction configured (authorized for any active capability).
                        </p>
                      )}
                    </div>

                    <div>
                      <h4 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[#9FB1CA]">
                        Metadata
                      </h4>
                      {selectedAgent.metadata &&
                      Object.keys(selectedAgent.metadata).length > 0 ? (
                        <pre className="max-h-64 overflow-auto rounded border border-[#243656] bg-[#0F1317] p-3 font-mono text-xs text-[#C9D1D9]">
                          {JSON.stringify(selectedAgent.metadata, null, 2)}
                        </pre>
                      ) : (
                        <p className="text-xs text-[#9FB1CA]">
                          No metadata recorded.
                        </p>
                      )}
                    </div>
                  </>
                )}
              </div>
            ) : (
              <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-8 text-center text-xs text-[#9FB1CA]">
                Select an agent to inspect details.
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
