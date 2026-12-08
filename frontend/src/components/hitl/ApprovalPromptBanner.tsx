"use client";

import {
  AlertCircle,
  CheckCircle2,
  Clock,
  ExternalLink,
  UserCheck,
  XCircle,
} from "lucide-react";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import {
  buildApprovalDecisionNotice,
  formatRemainingTime,
  isStaleWaitConflict,
  selectPromptableApprovalWait,
} from "@/lib/hitl/promptHelpers";
import { getHumanWaitsPage, respondToHumanWait } from "@/services/api";
import type { ApprovalDecision, HumanWait } from "@/types/hitl";

export interface ApprovalPromptBannerProps {
  authToken: string | null;
  pathname: string;
  onPendingCountChange?: (count: number) => void;
}

const POLL_INTERVAL_MS = 15_000;

export default function ApprovalPromptBanner({
  authToken,
  pathname,
  onPendingCountChange,
}: ApprovalPromptBannerProps) {
  const [pendingWaits, setPendingWaits] = useState<HumanWait[]>([]);
  const [snoozedIds, setSnoozedIds] = useState<Set<number>>(() => new Set());
  const [comment, setComment] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [notice, setNotice] = useState<{
    tone: "error" | "info";
    text: string;
  } | null>(null);

  const isMountedRef = useRef(true);
  useEffect(() => {
    isMountedRef.current = true;
    return () => {
      isMountedRef.current = false;
    };
  }, []);

  const refreshPending = useCallback(async () => {
    if (!authToken) {
      setPendingWaits([]);
      onPendingCountChange?.(0);
      return;
    }
    try {
      const page = await getHumanWaitsPage(
        { status: "PENDING", page: 0, size: 10 },
        authToken,
      );
      if (!isMountedRef.current) return;
      setPendingWaits(page.content);
      onPendingCountChange?.(page.totalElements ?? page.content.length);
    } catch {
      // Non-fatal background poll; keep existing state without disrupting workspace
    }
  }, [authToken, onPendingCountChange]);

  useEffect(() => {
    if (!authToken) {
      onPendingCountChange?.(0);
      return;
    }
    const initTimer = window.setTimeout(() => {
      void refreshPending();
    }, 0);
    const timer = window.setInterval(() => {
      if (document.visibilityState === "visible") {
        void refreshPending();
      }
    }, POLL_INTERVAL_MS);
    const onFocus = () => void refreshPending();
    window.addEventListener("focus", onFocus);
    return () => {
      window.clearTimeout(initTimer);
      window.clearInterval(timer);
      window.removeEventListener("focus", onFocus);
    };
  }, [authToken, refreshPending, onPendingCountChange]);

  const activeWait = useMemo(
    () => selectPromptableApprovalWait(pendingWaits, snoozedIds),
    [pendingWaits, snoozedIds],
  );

  const handleDecision = async (decision: ApprovalDecision) => {
    if (!authToken || !activeWait || submitting) return;
    setSubmitting(true);
    setNotice(null);
    try {
      const updated = await respondToHumanWait(
        activeWait.id,
        {
          decision,
          comment: comment.trim() || undefined,
        },
        authToken,
      );
      if (!isMountedRef.current) return;
      setComment("");
      setNotice(buildApprovalDecisionNotice(decision, updated));
      await refreshPending();
    } catch (err) {
      if (!isMountedRef.current) return;
      if (isStaleWaitConflict(err)) {
        setNotice({
          tone: "info",
          text: `Wait #${activeWait.id} was already resolved elsewhere. Refreshed queue.`,
        });
        await refreshPending();
      } else {
        setNotice({
          tone: "error",
          text:
            err instanceof Error
              ? err.message
              : "Failed to submit approval decision.",
        });
      }
    } finally {
      if (isMountedRef.current) {
        setSubmitting(false);
      }
    }
  };

  const handleWait = () => {
    if (!activeWait) return;
    setSnoozedIds((prev) => {
      const next = new Set(prev);
      next.add(activeWait.id);
      return next;
    });
    setComment("");
    setNotice(null);
  };

  // Avoid duplicating the full inbox on /approvals
  if (pathname === "/approvals" || pathname.startsWith("/approvals/")) {
    return null;
  }

  if (!activeWait && !notice) {
    return null;
  }

  const remaining = activeWait ? formatRemainingTime(activeWait.expiresAt) : null;

  return (
    <aside
      aria-label="Pending workflow approval"
      className="fixed bottom-4 right-4 z-40 w-[min(390px,calc(100vw-2rem))] rounded-xl border border-[#344D78] bg-[#0C1628]/95 p-4 shadow-2xl backdrop-blur-md"
    >
      {notice && !activeWait ? (
        <div className="flex items-start justify-between gap-2 text-xs">
          <div className="flex items-start gap-2 text-[#F1F5FA]">
            <AlertCircle
              className={`mt-0.5 h-4 w-4 shrink-0 ${
                notice.tone === "error" ? "text-rose-400" : "text-[#56CFA0]"
              }`}
              aria-hidden="true"
            />
            <div className="space-y-1">
              <p>{notice.text}</p>
              {notice.tone === "error" && (
                <Link
                  href="/approvals"
                  className="inline-flex items-center gap-1 font-medium text-[#F7B267] hover:underline"
                >
                  Open /approvals
                  <ExternalLink className="h-3 w-3" aria-hidden="true" />
                </Link>
              )}
            </div>
          </div>
          <button
            type="button"
            onClick={() => setNotice(null)}
            className="text-[#9FB1CA] hover:text-[#F1F5FA]"
          >
            Dismiss
          </button>
        </div>
      ) : activeWait ? (
        <div className="space-y-3">
          <div className="flex items-start justify-between gap-2">
            <div className="flex items-center gap-2">
              <div className="flex h-7 w-7 shrink-0 items-center justify-center rounded-md border border-[#E0A94B]/40 bg-[#E0A94B]/15 text-[#F0C674]">
                <UserCheck className="h-3.5 w-3.5" aria-hidden="true" />
              </div>
              <div>
                <p className="text-xs font-semibold text-[#F1F5FA]">
                  Approval Required
                </p>
                <p className="font-mono text-[10px] text-[#9FB1CA]">
                  Workflow #{activeWait.workflowId} · Exec #{activeWait.executionId}
                  {activeWait.taskKey ? ` · ${activeWait.taskKey}` : ""}
                </p>
              </div>
            </div>
            {remaining && (
              <span className="inline-flex items-center gap-1 rounded border border-[#E0A94B]/35 bg-[#E0A94B]/12 px-1.5 py-0.5 font-mono text-[10px] text-[#F0C674]">
                <Clock className="h-2.5 w-2.5" aria-hidden="true" />
                {remaining}
              </span>
            )}
          </div>

          <p className="line-clamp-3 text-xs leading-5 text-[#F1F5FA]">
            {activeWait.prompt}
          </p>

          <input
            type="text"
            value={comment}
            onChange={(e) => setComment(e.target.value)}
            placeholder="Optional decision note..."
            aria-label="Approval decision note"
            disabled={submitting}
            className="h-8 w-full rounded-md border border-[#243656] bg-[#070E1B] px-2.5 text-xs text-[#F1F5FA] placeholder:text-[#7489A8] focus:border-[#F59E3F] focus:outline-none"
          />

          {notice && (
            <p
              className={`text-[11px] ${
                notice.tone === "error" ? "text-rose-300" : "text-[#56CFA0]"
              }`}
            >
              {notice.text}
            </p>
          )}

          <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                disabled={submitting}
                onClick={() => void handleDecision("APPROVE")}
                className="inline-flex cursor-pointer items-center gap-1 rounded-md bg-[#2FA376] px-2.5 py-1.5 text-xs font-medium text-white transition-colors hover:bg-[#278963] disabled:opacity-50"
              >
                <CheckCircle2 className="h-3.5 w-3.5" aria-hidden="true" />
                Approve
              </button>
              <button
                type="button"
                disabled={submitting}
                onClick={() => void handleDecision("REJECT")}
                className="inline-flex cursor-pointer items-center gap-1 rounded-md border border-rose-500/40 bg-rose-500/15 px-2.5 py-1.5 text-xs font-medium text-rose-200 transition-colors hover:bg-rose-500/25 disabled:opacity-50"
              >
                <XCircle className="h-3.5 w-3.5" aria-hidden="true" />
                Reject
              </button>
              <button
                type="button"
                disabled={submitting}
                onClick={handleWait}
                title="Leave pending and decide later"
                className="inline-flex cursor-pointer items-center rounded-md border border-[#243656] bg-[#12203A] px-2.5 py-1.5 text-xs font-medium text-[#9FB1CA] transition-colors hover:bg-[#182948] hover:text-[#F1F5FA] disabled:opacity-50"
              >
                Wait
              </button>
            </div>
            <Link
              href="/approvals"
              className="inline-flex items-center gap-1 text-[11px] font-medium text-[#F7B267] hover:underline"
            >
              Queue
              <ExternalLink className="h-3 w-3" aria-hidden="true" />
            </Link>
          </div>
        </div>
      ) : null}
    </aside>
  );
}
