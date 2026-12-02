"use client";

import Button from "@mui/material/Button";
import {
  AlertCircle,
  CheckCircle2,
  Clock,
  ExternalLink,
  RefreshCw,
  RotateCcw,
  Send,
  ShieldAlert,
  UserCheck,
  XCircle,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from "react";

import { PageHeader } from "@/components/ui/PageHeader";
import { EmptyState } from "@/components/ui/StateViews";
import { AUTH_CHANGED_EVENT, getStoredAuthToken } from "@/lib/auth/session";
import {
  canCancelWait,
  canRespondToWait,
  canRetryResumeWait,
  isWaitExpired,
  sanitizeDecisionPayloadForDisplay,
  validateRespondForm,
} from "@/lib/hitl/helpers";
import {
  cancelHumanWait,
  getHumanWaitsPage,
  respondToHumanWait,
  retryHumanWaitResume,
} from "@/services/api";
import type {
  ApprovalDecision,
  HumanWait,
  HumanWaitStatus,
} from "@/types/hitl";
import { extractHttpStatus } from "@/utils/organizationHelpers";

const STATUS_OPTIONS: Array<HumanWaitStatus | "ALL"> = [
  "ALL",
  "PENDING",
  "APPROVED",
  "SIGNALLED",
  "REJECTED",
  "CANCELLED",
  "TIMED_OUT",
];

function statusBadgeClass(status: HumanWaitStatus): string {
  switch (status) {
    case "PENDING":
      return "border-amber-500/40 bg-amber-500/12 text-amber-300";
    case "APPROVED":
    case "SIGNALLED":
      return "border-emerald-500/40 bg-emerald-500/12 text-emerald-300";
    case "REJECTED":
    case "TIMED_OUT":
      return "border-rose-500/40 bg-rose-500/12 text-rose-300";
    case "CANCELLED":
      return "border-zinc-500/40 bg-zinc-500/12 text-zinc-300";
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

export default function ApprovalsInboxView() {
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

  const [statusFilter, setStatusFilter] = useState<HumanWaitStatus | "ALL">(
    "PENDING",
  );
  const [executionIdInput, setExecutionIdInput] = useState("");
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);
  const [waits, setWaits] = useState<HumanWait[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [refreshNonce, setRefreshNonce] = useState(0);

  // Action form state
  const [signalName, setSignalName] = useState("");
  const [comment, setComment] = useState("");
  const [payloadJson, setPayloadJson] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [actionSuccess, setActionSuccess] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const selectWait = useCallback((wait: HumanWait | null) => {
    setSelectedId(wait?.id ?? null);
    setFormError(null);
    setActionSuccess(null);
    setComment("");
    setPayloadJson("");
    setSignalName(wait?.expectedSignalName ?? "");
  }, []);

  const triggerRefresh = useCallback(() => {
    setRefreshNonce((n) => n + 1);
  }, []);

  useEffect(() => {
    if (!authToken) return;
    let cancelled = false;
    const parsedExecId = executionIdInput.trim()
      ? Number(executionIdInput.trim())
      : undefined;
    if (
      parsedExecId !== undefined &&
      (!Number.isInteger(parsedExecId) || parsedExecId <= 0)
    ) {
      Promise.resolve().then(() => {
        if (!cancelled) {
          setLoadError("Execution ID filter must be a positive integer.");
          setLoading(false);
        }
      });
      return () => {
        cancelled = true;
      };
    }

    Promise.resolve()
      .then(() => {
        if (!cancelled) {
          setLoading(true);
          setLoadError(null);
        }
        return getHumanWaitsPage(
          {
            status: statusFilter === "ALL" ? undefined : statusFilter,
            executionId: parsedExecId,
            page,
            size: 20,
          },
          authToken,
        );
      })
      .then((res) => {
        if (cancelled) return;
        setWaits(res.content);
        setTotalPages(res.totalPages ?? 0);
        setTotalElements(res.totalElements ?? res.content.length);
        setSelectedId((prev) => {
          if (prev !== null && res.content.some((w) => w.id === prev)) {
            return prev;
          }
          const first = res.content[0] ?? null;
          setSignalName(first?.expectedSignalName ?? "");
          return first?.id ?? null;
        });
      })
      .catch((err) => {
        if (cancelled) return;
        const status = extractHttpStatus(err);
        if (status === 401) {
          setLoadError("Your session has expired. Please sign in again.");
        } else if (status === 403) {
          setLoadError("You do not have permission to view human waits.");
        } else {
          setLoadError(
            err instanceof Error ? err.message : "Failed to load human waits.",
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
  }, [authToken, statusFilter, executionIdInput, page, refreshNonce]);

  const selectedWait = useMemo(
    () => waits.find((w) => w.id === selectedId) ?? null,
    [waits, selectedId],
  );

  const handleRespond = async (decision?: ApprovalDecision) => {
    if (!selectedWait || !authToken || submitting) return;
    setFormError(null);
    setActionSuccess(null);

    const validation = validateRespondForm(selectedWait, {
      decision,
      signalName,
      comment,
      payloadJson,
    });
    if (!validation.ok) {
      setFormError(validation.error);
      return;
    }

    setSubmitting(true);
    try {
      const updated = await respondToHumanWait(
        selectedWait.id,
        validation.body,
        authToken,
      );
      setWaits((prev) => prev.map((w) => (w.id === updated.id ? updated : w)));
      setActionSuccess(
        `Wait #${updated.id} transitioned to ${updated.status} (resume: ${updated.resumeDispatchStatus}).`,
      );
      setComment("");
      setPayloadJson("");
      triggerRefresh();
    } catch (err) {
      const status = extractHttpStatus(err);
      if (status === 409) {
        setFormError(
          "This wait was already resolved or expired. Refreshing inbox...",
        );
        triggerRefresh();
      } else {
        setFormError(
          err instanceof Error ? err.message : "Failed to submit response.",
        );
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleCancel = async () => {
    if (!selectedWait || !authToken || submitting || !canCancelWait(selectedWait))
      return;
    setFormError(null);
    setActionSuccess(null);
    setSubmitting(true);
    try {
      const updated = await cancelHumanWait(selectedWait.id, authToken);
      setWaits((prev) => prev.map((w) => (w.id === updated.id ? updated : w)));
      setActionSuccess(
        `Wait #${updated.id} cancelled and owning execution marked CANCELLED.`,
      );
      triggerRefresh();
    } catch (err) {
      setFormError(
        err instanceof Error ? err.message : "Failed to cancel human wait.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleRetryResume = async () => {
    if (
      !selectedWait ||
      !authToken ||
      submitting ||
      !canRetryResumeWait(selectedWait)
    )
      return;
    setFormError(null);
    setActionSuccess(null);
    setSubmitting(true);
    try {
      const updated = await retryHumanWaitResume(selectedWait.id, authToken);
      setWaits((prev) => prev.map((w) => (w.id === updated.id ? updated : w)));
      setActionSuccess(
        `Resume dispatch retried for wait #${updated.id} (status: ${updated.resumeDispatchStatus}).`,
      );
      triggerRefresh();
    } catch (err) {
      setFormError(
        err instanceof Error ? err.message : "Failed to retry resume dispatch.",
      );
    } finally {
      setSubmitting(false);
    }
  };

  const sanitizedStoredPayload = useMemo(
    () => sanitizeDecisionPayloadForDisplay(selectedWait?.decisionPayloadJson),
    [selectedWait?.decisionPayloadJson],
  );

  return (
    <div className="space-y-5 p-4 md:p-6">
      <PageHeader
        title="Approvals & Signals"
        subtitle="Review paused human-in-the-loop workflow waits, submit approvals or signals with structured payloads, and recover failed resumes."
        actions={
          <Button
            variant="outlined"
            size="small"
            onClick={triggerRefresh}
            disabled={loading || !authToken}
            startIcon={<RefreshCw className="h-3.5 w-3.5" />}
          >
            Refresh
          </Button>
        }
      />

      {!authToken ? (
        <div className="rounded-lg border border-amber-500/35 bg-amber-500/10 p-5 text-sm text-amber-200">
          <div className="flex items-center justify-between gap-3">
            <div className="flex items-center gap-2">
              <ShieldAlert className="h-4 w-4 shrink-0 text-amber-400" />
              <span>
                Sign in to inspect and respond to human-in-the-loop workflow
                waits.
              </span>
            </div>
            <Link
              href="/login"
              className="rounded-md border border-[#2F8F83] bg-[#2F8F83]/20 px-3 py-1.5 text-xs font-medium text-[#E6E8EB] hover:bg-[#2F8F83]/30"
            >
              Sign In
            </Link>
          </div>
        </div>
      ) : (
        <>
          {/* Filter bar */}
          <div className="flex flex-wrap items-center gap-3 rounded-lg border border-[#30363D] bg-[#161A1F] p-3">
            <div className="flex flex-wrap items-center gap-1.5">
              {STATUS_OPTIONS.map((st) => (
                <button
                  key={st}
                  type="button"
                  onClick={() => {
                    setStatusFilter(st);
                    setPage(0);
                  }}
                  className={`rounded-md border px-2.5 py-1 text-xs font-medium transition-colors ${
                    statusFilter === st
                      ? "border-[#2F8F83] bg-[#2F8F83]/20 text-[#E6E8EB]"
                      : "border-[#30363D] bg-[#111418] text-zinc-400 hover:text-zinc-200"
                  }`}
                >
                  {st}
                </button>
              ))}
            </div>

            <div className="ml-auto flex items-center gap-2">
              <input
                type="text"
                inputMode="numeric"
                value={executionIdInput}
                onChange={(e) => {
                  setExecutionIdInput(e.target.value);
                  setPage(0);
                }}
                placeholder="Filter execution ID..."
                aria-label="Filter by execution ID"
                className="h-8 w-44 rounded-md border border-[#30363D] bg-[#111418] px-2.5 font-mono text-xs text-[#E6E8EB] placeholder:text-zinc-500 focus:border-[#2F8F83] focus:outline-none"
              />
              <span className="font-mono text-xs text-zinc-500">
                {totalElements} total
              </span>
            </div>
          </div>

          {loadError && (
            <div
              role="alert"
              className="flex items-center gap-2 rounded-md border border-rose-500/40 bg-rose-500/10 px-3.5 py-2.5 text-xs text-rose-200"
            >
              <AlertCircle className="h-4 w-4 shrink-0 text-rose-400" />
              <span>{loadError}</span>
            </div>
          )}

          {loading && waits.length === 0 ? (
            <div className="rounded-lg border border-[#30363D] bg-[#161A1F] p-8 text-center text-xs text-zinc-400">
              Loading human waits...
            </div>
          ) : waits.length === 0 ? (
            <EmptyState
              title="No human waits found"
              description={
                statusFilter === "PENDING"
                  ? "No executions are currently paused awaiting approval or signal."
                  : `No human waits match status ${statusFilter}.`
              }
            />
          ) : (
            <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1.25fr)]">
              {/* Inbox List */}
              <div className="space-y-2">
                {waits.map((wait) => {
                  const selected = wait.id === selectedId;
                  const expired = isWaitExpired(wait);
                  return (
                    <button
                      key={wait.id}
                      type="button"
                      onClick={() => selectWait(wait)}
                      className={`w-full rounded-lg border p-3.5 text-left transition-colors ${
                        selected
                          ? "border-[#2F8F83] bg-[#1B2228]"
                          : "border-[#30363D] bg-[#161A1F] hover:border-[#414850]"
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2">
                          <UserCheck className="h-3.5 w-3.5 text-amber-300" />
                          <span className="font-mono text-xs font-semibold text-[#E6E8EB]">
                            Wait #{wait.id}
                          </span>
                          <span className="rounded border border-[#30363D] bg-[#111418] px-1.5 py-0.5 font-mono text-[10px] text-zinc-300">
                            {wait.waitType}
                          </span>
                        </div>
                        <span
                          className={`rounded border px-1.5 py-0.5 font-mono text-[10px] font-medium ${statusBadgeClass(
                            wait.status,
                          )}`}
                        >
                          {expired ? "EXPIRED (PENDING)" : wait.status}
                        </span>
                      </div>
                      <p className="mt-1.5 line-clamp-2 text-xs text-zinc-300">
                        {wait.prompt}
                      </p>
                      <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 font-mono text-[10px] text-zinc-500">
                        <span>WF #{wait.workflowId}</span>
                        <span>Exec #{wait.executionId}</span>
                        {wait.taskKey && <span>Task: {wait.taskKey}</span>}
                        {wait.resumeDispatchStatus === "FAILED" && (
                          <span className="text-rose-400">Resume FAILED</span>
                        )}
                      </div>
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

              {/* Selected Wait Detail & Actions */}
              {selectedWait && (
                <div className="space-y-4 rounded-lg border border-[#30363D] bg-[#161A1F] p-4">
                  <div className="flex flex-wrap items-start justify-between gap-2 border-b border-[#252A31] pb-3">
                    <div>
                      <div className="flex items-center gap-2">
                        <h2 className="text-sm font-semibold text-[#E6E8EB]">
                          Wait #{selectedWait.id} · {selectedWait.waitType}
                        </h2>
                        <span
                          className={`rounded border px-2 py-0.5 font-mono text-[10px] ${statusBadgeClass(
                            selectedWait.status,
                          )}`}
                        >
                          {selectedWait.status}
                        </span>
                      </div>
                      <div className="mt-1 flex flex-wrap items-center gap-3 font-mono text-[11px] text-zinc-400">
                        <Link
                          href={`/workflows/${selectedWait.workflowId}`}
                          className="inline-flex items-center gap-1 text-[#4FB8A9] hover:underline"
                        >
                          Workflow #{selectedWait.workflowId}
                          <ExternalLink className="h-3 w-3" />
                        </Link>
                        <span>Execution #{selectedWait.executionId}</span>
                        {selectedWait.taskKey && (
                          <span>Task: {selectedWait.taskKey}</span>
                        )}
                      </div>
                    </div>
                  </div>

                  <div className="rounded-md border border-[#252A31] bg-[#111418] p-3">
                    <p className="text-[11px] font-medium uppercase tracking-wider text-zinc-500">
                      Prompt
                    </p>
                    <p className="mt-1 whitespace-pre-wrap text-xs text-[#E6E8EB]">
                      {selectedWait.prompt}
                    </p>
                  </div>

                  <div className="grid grid-cols-2 gap-2.5 text-xs">
                    <div className="rounded border border-[#252A31] bg-[#111418] p-2.5">
                      <p className="text-[10px] uppercase text-zinc-500">
                        Created
                      </p>
                      <p className="mt-0.5 font-mono text-[11px] text-zinc-300">
                        {formatTs(selectedWait.createdAt)}
                      </p>
                    </div>
                    <div className="rounded border border-[#252A31] bg-[#111418] p-2.5">
                      <p className="flex items-center gap-1 text-[10px] uppercase text-zinc-500">
                        <Clock className="h-3 w-3" /> Expires
                      </p>
                      <p className="mt-0.5 font-mono text-[11px] text-zinc-300">
                        {selectedWait.expiresAt
                          ? formatTs(selectedWait.expiresAt)
                          : "No timeout"}
                      </p>
                    </div>
                    <div className="rounded border border-[#252A31] bg-[#111418] p-2.5">
                      <p className="text-[10px] uppercase text-zinc-500">
                        Resume Dispatch
                      </p>
                      <p className="mt-0.5 font-mono text-[11px] text-zinc-300">
                        {selectedWait.resumeDispatchStatus}
                      </p>
                    </div>
                    <div className="rounded border border-[#252A31] bg-[#111418] p-2.5">
                      <p className="text-[10px] uppercase text-zinc-500">
                        Responded By
                      </p>
                      <p className="mt-0.5 truncate font-mono text-[11px] text-zinc-300">
                        {selectedWait.respondedByEmail ?? "—"}
                      </p>
                    </div>
                  </div>

                  {selectedWait.resumeFailureReason && (
                    <div
                      role="alert"
                      className="rounded-md border border-rose-500/40 bg-rose-500/10 p-3 text-xs text-rose-200"
                    >
                      <p className="font-semibold">Resume Dispatch Failure</p>
                      <p className="mt-1 font-mono text-[11px]">
                        {selectedWait.resumeFailureReason}
                      </p>
                    </div>
                  )}

                  {selectedWait.decisionComment && (
                    <div className="rounded-md border border-[#252A31] bg-[#111418] p-3 text-xs">
                      <p className="text-[10px] uppercase text-zinc-500">
                        Decision Comment
                      </p>
                      <p className="mt-1 text-zinc-200">
                        {selectedWait.decisionComment}
                      </p>
                    </div>
                  )}

                  {sanitizedStoredPayload && (
                    <div className="rounded-md border border-[#252A31] bg-[#111418] p-3 text-xs">
                      <p className="text-[10px] uppercase text-zinc-500">
                        Recorded Payload (Sensitive Keys Redacted)
                      </p>
                      <pre className="mt-1 max-h-40 overflow-auto font-mono text-[11px] text-zinc-300">
                        {sanitizedStoredPayload}
                      </pre>
                    </div>
                  )}

                  {formError && (
                    <div
                      role="alert"
                      className="flex items-center gap-2 rounded-md border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-200"
                    >
                      <AlertCircle className="h-3.5 w-3.5 shrink-0 text-rose-400" />
                      <span>{formError}</span>
                    </div>
                  )}

                  {actionSuccess && (
                    <div
                      role="status"
                      className="flex items-center gap-2 rounded-md border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-200"
                    >
                      <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-emerald-400" />
                      <span>{actionSuccess}</span>
                    </div>
                  )}

                  {/* PENDING Response Form */}
                  {canRespondToWait(selectedWait) && (
                    <div className="space-y-3 border-t border-[#252A31] pt-3">
                      <p className="text-xs font-semibold text-[#E6E8EB]">
                        {selectedWait.waitType === "APPROVAL"
                          ? "Submit Approval Decision"
                          : "Send External Signal"}
                      </p>

                      {selectedWait.waitType === "SIGNAL" && (
                        <div>
                          <label
                            htmlFor="hitl-signal-name"
                            className="mb-1 block text-[11px] text-zinc-400"
                          >
                            Signal Name (expected:{" "}
                            <span className="font-mono text-[#4FB8A9]">
                              {selectedWait.expectedSignalName}
                            </span>
                            )
                          </label>
                          <input
                            id="hitl-signal-name"
                            type="text"
                            value={signalName}
                            onChange={(e) => setSignalName(e.target.value)}
                            className="h-8 w-full rounded-md border border-[#30363D] bg-[#111418] px-2.5 font-mono text-xs text-[#E6E8EB] focus:border-[#2F8F83] focus:outline-none"
                          />
                        </div>
                      )}

                      <div>
                        <label
                          htmlFor="hitl-comment"
                          className="mb-1 block text-[11px] text-zinc-400"
                        >
                          Comment (optional, max 1000 chars)
                        </label>
                        <input
                          id="hitl-comment"
                          type="text"
                          maxLength={1000}
                          value={comment}
                          onChange={(e) => setComment(e.target.value)}
                          placeholder="Reason or audit note"
                          className="h-8 w-full rounded-md border border-[#30363D] bg-[#111418] px-2.5 text-xs text-[#E6E8EB] placeholder:text-zinc-500 focus:border-[#2F8F83] focus:outline-none"
                        />
                      </div>

                      <div>
                        <label
                          htmlFor="hitl-payload"
                          className="mb-1 block text-[11px] text-zinc-400"
                        >
                          Structured JSON Payload (optional, passed to
                          downstream tasks; no {"{{secret:...}}"})
                        </label>
                        <textarea
                          id="hitl-payload"
                          rows={3}
                          value={payloadJson}
                          onChange={(e) => setPayloadJson(e.target.value)}
                          placeholder='{"ticket": "CHG-101", "approvedEnv": "prod"}'
                          className="w-full rounded-md border border-[#30363D] bg-[#111418] p-2.5 font-mono text-xs text-[#E6E8EB] placeholder:text-zinc-500 focus:border-[#2F8F83] focus:outline-none"
                        />
                      </div>

                      <div className="flex flex-wrap items-center gap-2">
                        {selectedWait.waitType === "APPROVAL" ? (
                          <>
                            <Button
                              variant="contained"
                              size="small"
                              disabled={submitting}
                              onClick={() => void handleRespond("APPROVE")}
                              startIcon={<CheckCircle2 className="h-3.5 w-3.5" />}
                            >
                              {submitting ? "Submitting..." : "Approve & Resume"}
                            </Button>
                            <Button
                              variant="outlined"
                              color="error"
                              size="small"
                              disabled={submitting}
                              onClick={() => void handleRespond("REJECT")}
                              startIcon={<XCircle className="h-3.5 w-3.5" />}
                            >
                              Reject & Cancel
                            </Button>
                          </>
                        ) : (
                          <Button
                            variant="contained"
                            size="small"
                            disabled={submitting}
                            onClick={() => void handleRespond(undefined)}
                            startIcon={<Send className="h-3.5 w-3.5" />}
                          >
                            {submitting ? "Sending..." : "Send Signal & Resume"}
                          </Button>
                        )}

                        {canCancelWait(selectedWait) && (
                          <Button
                            variant="text"
                            color="warning"
                            size="small"
                            disabled={submitting}
                            onClick={() => void handleCancel()}
                            className="ml-auto"
                          >
                            Cancel Wait
                          </Button>
                        )}
                      </div>
                    </div>
                  )}

                  {/* FAILED Resume Dispatch Recovery */}
                  {canRetryResumeWait(selectedWait) && (
                    <div className="border-t border-[#252A31] pt-3">
                      <Button
                        variant="contained"
                        color="warning"
                        size="small"
                        disabled={submitting}
                        onClick={() => void handleRetryResume()}
                        startIcon={<RotateCcw className="h-3.5 w-3.5" />}
                      >
                        {submitting
                          ? "Retrying..."
                          : "Retry Execution Resume Dispatch"}
                      </Button>
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </>
      )}
    </div>
  );
}
