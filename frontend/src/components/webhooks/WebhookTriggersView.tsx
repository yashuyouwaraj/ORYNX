"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  Check,
  CheckCircle2,
  Copy,
  ExternalLink,
  KeyRound,
  Plus,
  Power,
  RefreshCw,
  ShieldAlert,
  Trash2,
  Webhook,
  X,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { EmptyState } from "@/components/ui/StateViews";
import { AUTH_CHANGED_EVENT, getStoredAuthToken } from "@/lib/auth/session";
import {
  buildWebhookIngressPath,
  validateCreateWebhookTriggerForm,
} from "@/lib/webhooks/helpers";
import {
  createWebhookTrigger,
  deleteWebhookTrigger,
  disableWebhookTrigger,
  enableWebhookTrigger,
  getWebhookDeliveriesPage,
  getWebhookTriggersPage,
  getWorkflowsPage,
} from "@/services/api";
import type {
  WebhookDelivery,
  WebhookDeliveryStatus,
  WebhookTrigger,
} from "@/types/webhook";
import type { Workflow } from "@/types/workflow";
import { extractHttpStatus } from "@/utils/organizationHelpers";

function deliveryBadgeClass(status: WebhookDeliveryStatus): string {
  switch (status) {
    case "DISPATCHED":
    case "ACCEPTED":
      return "border-emerald-500/40 bg-emerald-500/12 text-emerald-300";
    case "DUPLICATE":
      return "border-amber-500/40 bg-amber-500/12 text-amber-300";
    case "FAILED":
    case "REJECTED":
      return "border-rose-500/40 bg-rose-500/12 text-rose-300";
  }
}

function formatTs(ts?: number | null): string {
  if (!ts) return "—";
  try {
    return new Date(ts).toLocaleString();
  } catch {
    return String(ts);
  }
}

export default function WebhookTriggersView() {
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

  const [triggers, setTriggers] = useState<WebhookTrigger[]>([]);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);

  // Deliveries audit state
  const [deliveries, setDeliveries] = useState<WebhookDelivery[]>([]);
  const [deliveriesLoading, setDeliveriesLoading] = useState(false);
  const [deliveriesError, setDeliveriesError] = useState<string | null>(null);
  const [deliveriesPage, setDeliveriesPage] = useState(0);
  const [deliveriesTotalPages, setDeliveriesTotalPages] = useState(0);

  // Create form state
  const [showCreateForm, setShowCreateForm] = useState(false);
  const [workflows, setWorkflows] = useState<Workflow[]>([]);
  const [workflowIdInput, setWorkflowIdInput] = useState("");
  const [triggerKey, setTriggerKey] = useState("");
  const [name, setName] = useState("");
  const [eventType, setEventType] = useState("");
  const [signingSecretInput, setSigningSecretInput] = useState("");
  const [replayWindowSeconds, setReplayWindowSeconds] = useState("300");
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);

  // One-time secret banner (cleared on dismiss)
  const [oneTimeSecret, setOneTimeSecret] = useState<{
    triggerKey: string;
    secret: string;
  } | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const [triggersNonce, setTriggersNonce] = useState(0);
  const [deliveriesNonce, setDeliveriesNonce] = useState(0);

  const refreshTriggers = useCallback(() => {
    setTriggersNonce((n) => n + 1);
  }, []);

  const refreshDeliveries = useCallback(() => {
    setDeliveriesNonce((n) => n + 1);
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
        return getWebhookTriggersPage(authToken, page, 20);
      })
      .then((res) => {
        if (cancelled) return;
        setTriggers(res.content);
        setTotalPages(res.totalPages ?? 0);
        setSelectedId((prev) => {
          if (prev !== null && res.content.some((t) => t.id === prev)) {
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
            err instanceof Error
              ? err.message
              : "Failed to load webhook triggers.",
          );
        }
      })
      .finally(() => {
        if (!cancelled) {
          setLoading(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [authToken, page, triggersNonce]);

  useEffect(() => {
    if (!authToken || !showCreateForm) return;
    let cancelled = false;
    getWorkflowsPage(authToken, 0, 50)
      .then((res) => {
        if (cancelled) return;
        setWorkflows(res.content);
        if (!workflowIdInput && res.content[0]) {
          setWorkflowIdInput(String(res.content[0].id));
        }
      })
      .catch(() => {
        // Fallback manual workflowId input remains usable
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, showCreateForm, workflowIdInput]);

  const selectedTrigger = useMemo(
    () => triggers.find((t) => t.id === selectedId) ?? null,
    [triggers, selectedId],
  );

  useEffect(() => {
    if (!authToken || !selectedId) {
      return;
    }
    let cancelled = false;
    Promise.resolve()
      .then(() => {
        if (!cancelled) {
          setDeliveriesLoading(true);
          setDeliveriesError(null);
        }
        return getWebhookDeliveriesPage(
          selectedId,
          authToken,
          deliveriesPage,
          15,
        );
      })
      .then((res) => {
        if (cancelled) return;
        setDeliveries(res.content);
        setDeliveriesTotalPages(res.totalPages ?? 0);
      })
      .catch((err) => {
        if (cancelled) return;
        setDeliveriesError(
          err instanceof Error
            ? err.message
            : "Failed to load webhook deliveries.",
        );
      })
      .finally(() => {
        if (!cancelled) {
          setDeliveriesLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, selectedId, deliveriesPage, deliveriesNonce]);

  const copyToClipboard = (id: string, value: string) => {
    if (typeof navigator !== "undefined" && navigator.clipboard) {
      void navigator.clipboard.writeText(value);
      setCopiedKey(id);
      window.setTimeout(() => setCopiedKey(null), 1800);
    }
  };

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!authToken || submitting) return;
    setFormError(null);
    setActionError(null);
    setActionSuccess(null);

    const validation = validateCreateWebhookTriggerForm({
      workflowId: workflowIdInput,
      triggerKey,
      name,
      eventType,
      signingSecret: signingSecretInput,
      replayWindowSeconds,
    });
    if (!validation.ok) {
      setFormError(validation.error);
      return;
    }

    setSubmitting(true);
    try {
      const created = await createWebhookTrigger(validation.payload, authToken);
      if (created.signingSecret) {
        setOneTimeSecret({
          triggerKey: created.triggerKey,
          secret: created.signingSecret,
        });
      }
      setTriggerKey("");
      setName("");
      setEventType("");
      setSigningSecretInput("");
      setReplayWindowSeconds("300");
      setShowCreateForm(false);
      setActionSuccess(`Webhook trigger '${created.triggerKey}' registered.`);
      setSelectedId(created.id);
      refreshTriggers();
    } catch (err) {
      setFormError(
        err instanceof Error
          ? err.message
          : "Failed to register webhook trigger.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleToggleEnabled = async (trigger: WebhookTrigger) => {
    if (!authToken || submitting) return;
    setActionError(null);
    setActionSuccess(null);
    setSubmitting(true);
    try {
      const updated = trigger.enabled
        ? await disableWebhookTrigger(trigger.id, authToken)
        : await enableWebhookTrigger(trigger.id, authToken);
      setTriggers((prev) =>
        prev.map((t) => (t.id === updated.id ? updated : t)),
      );
      setActionSuccess(
        `Trigger '${updated.triggerKey}' ${updated.enabled ? "enabled" : "disabled"}.`,
      );
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to update trigger state.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleDelete = async (trigger: WebhookTrigger) => {
    if (!authToken || submitting) return;
    setActionError(null);
    setActionSuccess(null);
    setSubmitting(true);
    try {
      await deleteWebhookTrigger(trigger.id, authToken);
      setActionSuccess(`Trigger '${trigger.triggerKey}' deleted.`);
      if (oneTimeSecret?.triggerKey === trigger.triggerKey) {
        setOneTimeSecret(null);
      }
      refreshTriggers();
    } catch (err) {
      setActionError(
        err instanceof Error ? err.message : "Failed to delete trigger.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="space-y-5 p-4 md:p-6">
      <PageHeader
        title="Webhook Triggers"
        subtitle="Manage HMAC-SHA256 authenticated inbound webhook triggers and inspect durable delivery audit history."
        actions={
          <div className="flex items-center gap-2">
            <Button
              variant="outlined"
              size="small"
              onClick={refreshTriggers}
              disabled={loading || !authToken}
              startIcon={<RefreshCw className="h-3.5 w-3.5" />}
            >
              Refresh
            </Button>
            {authToken && (
              <Button
                variant="contained"
                size="small"
                onClick={() => {
                  setShowCreateForm((v) => !v);
                  setFormError(null);
                }}
                startIcon={<Plus className="h-3.5 w-3.5" />}
              >
                {showCreateForm ? "Close Form" : "Register Trigger"}
              </Button>
            )}
          </div>
        }
      />

      {!authToken ? (
        <div className="rounded-lg border border-amber-500/35 bg-amber-500/10 p-5 text-sm text-amber-200">
          <div className="flex items-center justify-between gap-3">
            <div className="flex items-center gap-2">
              <ShieldAlert className="h-4 w-4 shrink-0 text-amber-400" />
              <span>
                Sign in to register webhook triggers and view delivery history.
              </span>
            </div>
            <Link
              href="/login"
              className="rounded-md border border-[#F59E3F] bg-[#F59E3F]/20 px-3 py-1.5 text-xs font-medium text-[#F1F5FA] hover:bg-[#F59E3F]/30"
            >
              Sign In
            </Link>
          </div>
        </div>
      ) : (
        <>
          {/* One-time Signing Secret Banner */}
          {oneTimeSecret && (
            <div
              role="status"
              className="rounded-lg border border-amber-500/50 bg-amber-500/10 p-4 text-xs text-amber-100"
            >
              <div className="flex items-start justify-between gap-3">
                <div className="space-y-1.5">
                  <p className="flex items-center gap-1.5 font-semibold text-amber-300">
                    <KeyRound className="h-4 w-4" />
                    One-Time Signing Secret for &apos;{oneTimeSecret.triggerKey}
                    &apos;
                  </p>
                  <p className="text-amber-200/90">
                    Copy this HMAC-SHA256 signing secret now. It is encrypted at
                    rest and will never be shown again.
                  </p>
                  <div className="flex items-center gap-2 pt-1">
                    <code className="rounded border border-amber-500/30 bg-[#070E1B] px-2.5 py-1 font-mono text-[11px] text-amber-200">
                      {oneTimeSecret.secret}
                    </code>
                    <button
                      type="button"
                      onClick={() =>
                        copyToClipboard("one-time-secret", oneTimeSecret.secret)
                      }
                      className="inline-flex items-center gap-1 rounded border border-[#243656] bg-[#12203A] px-2 py-1 text-[11px] text-zinc-200 hover:border-[#F59E3F]"
                    >
                      {copiedKey === "one-time-secret" ? (
                        <>
                          <Check className="h-3 w-3 text-[#F7B267]" />
                          Copied
                        </>
                      ) : (
                        <>
                          <Copy className="h-3 w-3" />
                          Copy Secret
                        </>
                      )}
                    </button>
                  </div>
                </div>
                <button
                  type="button"
                  aria-label="Dismiss one-time secret banner"
                  onClick={() => setOneTimeSecret(null)}
                  className="rounded p-1 text-amber-300 hover:bg-amber-500/20"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
            </div>
          )}

          {/* Create Form */}
          {showCreateForm && (
            <form
              onSubmit={(e) => void handleCreate(e)}
              className="space-y-3 rounded-lg border border-[#243656] bg-[#0C1628] p-4"
            >
              <p className="text-xs font-semibold uppercase tracking-wider text-zinc-300">
                Register Inbound Webhook Trigger
              </p>

              {formError && (
                <div
                  role="alert"
                  className="flex items-center gap-2 rounded-md border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
                >
                  <AlertCircle className="h-3.5 w-3.5 shrink-0 text-rose-400" />
                  <span>{formError}</span>
                </div>
              )}

              <div className="grid gap-3 md:grid-cols-3">
                <div>
                  <label
                    htmlFor="wh-workflow-id"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Target Workflow
                  </label>
                  {workflows.length > 0 ? (
                    <select
                      id="wh-workflow-id"
                      value={workflowIdInput}
                      onChange={(e) => setWorkflowIdInput(e.target.value)}
                      className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                    >
                      <option value="">Select workflow...</option>
                      {workflows.map((wf) => (
                        <option key={wf.id} value={String(wf.id)}>
                          #{wf.id} — {wf.name}
                        </option>
                      ))}
                    </select>
                  ) : (
                    <input
                      id="wh-workflow-id"
                      type="number"
                      min={1}
                      value={workflowIdInput}
                      onChange={(e) => setWorkflowIdInput(e.target.value)}
                      placeholder="Workflow ID"
                      className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                    />
                  )}
                </div>

                <div>
                  <label
                    htmlFor="wh-trigger-key"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Trigger Key (lowercase slug)
                  </label>
                  <input
                    id="wh-trigger-key"
                    type="text"
                    value={triggerKey}
                    onChange={(e) => setTriggerKey(e.target.value)}
                    placeholder="github-deploy-hook"
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>

                <div>
                  <label
                    htmlFor="wh-name"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Display Name
                  </label>
                  <input
                    id="wh-name"
                    type="text"
                    maxLength={120}
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                    placeholder="GitHub Production Push"
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>

                <div>
                  <label
                    htmlFor="wh-event-type"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Expected Event Type
                  </label>
                  <input
                    id="wh-event-type"
                    type="text"
                    value={eventType}
                    onChange={(e) => setEventType(e.target.value)}
                    placeholder="push"
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>

                <div>
                  <label
                    htmlFor="wh-replay-window"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Replay Window (30–3600 sec)
                  </label>
                  <input
                    id="wh-replay-window"
                    type="number"
                    min={30}
                    max={3600}
                    value={replayWindowSeconds}
                    onChange={(e) => setReplayWindowSeconds(e.target.value)}
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>

                <div>
                  <label
                    htmlFor="wh-signing-secret"
                    className="mb-1 block text-[11px] text-zinc-400"
                  >
                    Custom Signing Secret (optional, min 16 chars)
                  </label>
                  <input
                    id="wh-signing-secret"
                    type="password"
                    autoComplete="new-password"
                    value={signingSecretInput}
                    onChange={(e) => setSigningSecretInput(e.target.value)}
                    placeholder="Leave blank to auto-generate"
                    className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 font-mono text-xs text-[#F1F5FA] focus:border-[#F59E3F] focus:outline-none"
                  />
                </div>
              </div>

              <div className="flex justify-end gap-2 pt-1">
                <Button
                  type="button"
                  variant="text"
                  size="small"
                  onClick={() => setShowCreateForm(false)}
                >
                  Cancel
                </Button>
                <Button
                  type="submit"
                  variant="contained"
                  size="small"
                  disabled={submitting}
                >
                  {submitting ? "Registering..." : "Create Trigger"}
                </Button>
              </div>
            </form>
          )}

          {loadError && (
            <div
              role="alert"
              className="flex items-center gap-2 rounded-md border border-rose-500/40 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-200"
            >
              <AlertCircle className="h-4 w-4 shrink-0 text-rose-400" />
              <span>{loadError}</span>
            </div>
          )}

          {actionError && (
            <div
              role="alert"
              className="flex items-center gap-2 rounded-md border border-rose-500/40 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-200"
            >
              <AlertCircle className="h-4 w-4 shrink-0 text-rose-400" />
              <span>{actionError}</span>
            </div>
          )}

          {actionSuccess && (
            <div
              role="status"
              className="flex items-center gap-2 rounded-md border border-emerald-500/40 bg-emerald-500/10 px-3.5 py-2.5 text-xs text-emerald-200"
            >
              <CheckCircle2 className="h-4 w-4 shrink-0 text-emerald-400" />
              <span>{actionSuccess}</span>
            </div>
          )}

          {loading && triggers.length === 0 ? (
            <div className="rounded-lg border border-[#243656] bg-[#0C1628] p-8 text-center text-xs text-zinc-400">
              Loading webhook triggers...
            </div>
          ) : triggers.length === 0 ? (
            <EmptyState
              title="No webhook triggers registered"
              description="Register an HMAC-SHA256 webhook trigger to dispatch workflows from external events."
            />
          ) : (
            <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1.35fr)]">
              {/* Trigger List */}
              <div className="space-y-2">
                {triggers.map((trigger) => {
                  const selected = trigger.id === selectedId;
                  return (
                    <button
                      key={trigger.id}
                      type="button"
                      onClick={() => {
                        setSelectedId(trigger.id);
                        setDeliveriesPage(0);
                      }}
                      className={`w-full rounded-lg border p-3.5 text-left transition-colors ${
                        selected
                          ? "border-[#F59E3F] bg-[#1B2228]"
                          : "border-[#243656] bg-[#0C1628] hover:border-[#344D78]"
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2">
                          <Webhook className="h-3.5 w-3.5 text-[#F7B267]" />
                          <span className="text-xs font-semibold text-[#F1F5FA]">
                            {trigger.name}
                          </span>
                        </div>
                        <span
                          className={`rounded border px-1.5 py-0.5 font-mono text-[10px] ${
                            trigger.enabled
                              ? "border-emerald-500/40 bg-emerald-500/12 text-emerald-300"
                              : "border-zinc-500/40 bg-zinc-500/12 text-zinc-400"
                          }`}
                        >
                          {trigger.enabled ? "ENABLED" : "DISABLED"}
                        </span>
                      </div>
                      <p className="mt-1 font-mono text-[11px] text-zinc-400">
                        {trigger.triggerKey} · event: {trigger.eventType}
                      </p>
                      <p className="mt-1 font-mono text-[10px] text-zinc-500">
                        WF #{trigger.workflowId} · replay window{" "}
                        {trigger.replayWindowSeconds}s
                      </p>
                    </button>
                  );
                })}

                {totalPages > 1 && (
                  <div className="flex items-center justify-between pt-2 text-xs text-zinc-400">
                    <Button
                      size="small"
                      variant="outlined"
                      disabled={page <= 0 || loading}
                      onClick={() => setPage((p) => Math.max(0, p - 1))}
                    >
                      Previous
                    </Button>
                    <span className="font-mono">
                      Page {page + 1} / {totalPages}
                    </span>
                    <Button
                      size="small"
                      variant="outlined"
                      disabled={page + 1 >= totalPages || loading}
                      onClick={() => setPage((p) => p + 1)}
                    >
                      Next
                    </Button>
                  </div>
                )}
              </div>

              {/* Selected Trigger Detail + Delivery Audit History */}
              {selectedTrigger && (
                <div className="space-y-4 rounded-lg border border-[#243656] bg-[#0C1628] p-4">
                  <div className="flex flex-wrap items-start justify-between gap-2 border-b border-[#1B2B48] pb-3">
                    <div>
                      <h2 className="text-sm font-semibold text-[#F1F5FA]">
                        {selectedTrigger.name}
                      </h2>
                      <div className="mt-1 flex flex-wrap items-center gap-3 font-mono text-[11px] text-zinc-400">
                        <Link
                          href={`/workflows/${selectedTrigger.workflowId}`}
                          className="inline-flex items-center gap-1 text-[#F7B267] hover:underline"
                        >
                          Workflow #{selectedTrigger.workflowId}
                          <ExternalLink className="h-3 w-3" />
                        </Link>
                        <span>Event: {selectedTrigger.eventType}</span>
                        <span>
                          Window: {selectedTrigger.replayWindowSeconds}s
                        </span>
                      </div>
                    </div>

                    <div className="flex items-center gap-1.5">
                      <Button
                        size="small"
                        variant="outlined"
                        disabled={submitting}
                        onClick={() => void handleToggleEnabled(selectedTrigger)}
                        startIcon={<Power className="h-3.5 w-3.5" />}
                      >
                        {selectedTrigger.enabled ? "Disable" : "Enable"}
                      </Button>
                      <Button
                        size="small"
                        variant="outlined"
                        color="error"
                        disabled={submitting}
                        onClick={() => void handleDelete(selectedTrigger)}
                        startIcon={<Trash2 className="h-3.5 w-3.5" />}
                      >
                        Delete
                      </Button>
                    </div>
                  </div>

                  <div className="rounded-md border border-[#1B2B48] bg-[#070E1B] p-3 text-xs">
                    <p className="text-[10px] uppercase text-zinc-500">
                      Ingress Endpoint (HMAC-SHA256 Signed)
                    </p>
                    <div className="mt-1 flex items-center justify-between gap-2">
                      <code className="truncate font-mono text-[11px] text-[#F7B267]">
                        POST {buildWebhookIngressPath(selectedTrigger.triggerKey)}
                      </code>
                      <button
                        type="button"
                        onClick={() =>
                          copyToClipboard(
                            "ingress-path",
                            buildWebhookIngressPath(selectedTrigger.triggerKey),
                          )
                        }
                        className="inline-flex shrink-0 items-center gap-1 rounded border border-[#243656] bg-[#12203A] px-2 py-0.5 text-[10px] text-zinc-300 hover:border-[#F59E3F]"
                      >
                        {copiedKey === "ingress-path" ? (
                          <>
                            <Check className="h-3 w-3 text-[#F7B267]" />
                            Copied
                          </>
                        ) : (
                          <>
                            <Copy className="h-3 w-3" />
                            Copy Path
                          </>
                        )}
                      </button>
                    </div>
                  </div>

                  {/* Delivery Audit History */}
                  <div className="space-y-2">
                    <div className="flex items-center justify-between">
                      <p className="text-xs font-semibold text-[#F1F5FA]">
                        Delivery Audit History
                      </p>
                      <button
                        type="button"
                        onClick={refreshDeliveries}
                        disabled={deliveriesLoading}
                        className="text-[11px] text-[#F7B267] hover:underline disabled:opacity-50"
                      >
                        Refresh deliveries
                      </button>
                    </div>

                    {deliveriesError && (
                      <div
                        role="alert"
                        className="rounded border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
                      >
                        {deliveriesError}
                      </div>
                    )}

                    {deliveriesLoading && deliveries.length === 0 ? (
                      <p className="py-4 text-center text-xs text-zinc-500">
                        Loading deliveries...
                      </p>
                    ) : deliveries.length === 0 ? (
                      <p className="rounded border border-[#1B2B48] bg-[#070E1B] py-6 text-center text-xs text-zinc-500">
                        No webhook deliveries recorded for this trigger yet.
                      </p>
                    ) : (
                      <div className="space-y-1.5">
                        {deliveries.map((d) => (
                          <div
                            key={d.id}
                            className="rounded-md border border-[#1B2B48] bg-[#070E1B] p-2.5 text-xs"
                          >
                            <div className="flex items-center justify-between gap-2">
                              <span className="truncate font-mono text-[11px] text-zinc-200">
                                {d.deliveryId}
                              </span>
                              <span
                                className={`rounded border px-1.5 py-0.5 font-mono text-[10px] ${deliveryBadgeClass(
                                  d.status,
                                )}`}
                              >
                                {d.status}
                              </span>
                            </div>
                            <div className="mt-1 flex flex-wrap items-center gap-x-3 gap-y-0.5 font-mono text-[10px] text-zinc-500">
                              <span>Event: {d.eventType}</span>
                              <span>{formatTs(d.receivedAt)}</span>
                              {d.executionId && (
                                <Link
                                  href={`/workflows/${selectedTrigger.workflowId}`}
                                  className="text-[#F7B267] hover:underline"
                                >
                                  Exec #{d.executionId}
                                </Link>
                              )}
                            </div>
                            {d.failureReason && (
                              <p className="mt-1 font-mono text-[10px] text-rose-300">
                                {d.failureReason}
                              </p>
                            )}
                          </div>
                        ))}

                        {deliveriesTotalPages > 1 && (
                          <div className="flex items-center justify-between pt-1 text-xs text-zinc-400">
                            <Button
                              size="small"
                              variant="outlined"
                              disabled={deliveriesPage <= 0 || deliveriesLoading}
                              onClick={() =>
                                setDeliveriesPage((p) => Math.max(0, p - 1))
                              }
                            >
                              Previous
                            </Button>
                            <span className="font-mono">
                              Page {deliveriesPage + 1} / {deliveriesTotalPages}
                            </span>
                            <Button
                              size="small"
                              variant="outlined"
                              disabled={
                                deliveriesPage + 1 >= deliveriesTotalPages ||
                                deliveriesLoading
                              }
                              onClick={() => setDeliveriesPage((p) => p + 1)}
                            >
                              Next
                            </Button>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                </div>
              )}
            </div>
          )}
        </>
      )}
    </div>
  );
}
