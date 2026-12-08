import type { ApprovalDecision, HumanWait } from "../../types/hitl";

/**
 * Selects the highest-priority pending APPROVAL wait eligible for an in-app prompt,
 * skipping any waits the user explicitly deferred ("Wait") in this session.
 */
export function selectPromptableApprovalWait(
  waits: HumanWait[],
  snoozedWaitIds: ReadonlySet<number>,
  nowMs = Date.now(),
): HumanWait | null {
  for (const wait of waits) {
    if (wait.waitType !== "APPROVAL") continue;
    if (wait.status !== "PENDING") continue;
    if (typeof wait.expiresAt === "number" && nowMs >= wait.expiresAt) continue;
    if (snoozedWaitIds.has(wait.id)) continue;
    return wait;
  }
  return null;
}

/**
 * Detects backend 404/409 responses indicating an approval was already resolved,
 * cancelled, or timed out elsewhere so the UI can refresh cleanly.
 */
export function isStaleWaitConflict(err: unknown): boolean {
  if (!err || typeof err !== "object") return false;
  const status = (err as { status?: unknown }).status;
  return status === 404 || status === 409;
}

export function formatRemainingTime(
  expiresAt?: number | null,
  nowMs = Date.now(),
): string | null {
  if (typeof expiresAt !== "number" || !Number.isFinite(expiresAt)) {
    return null;
  }
  const diffSec = Math.max(0, Math.floor((expiresAt - nowMs) / 1000));
  if (diffSec < 60) return `${diffSec}s left`;
  const diffMin = Math.floor(diffSec / 60);
  if (diffMin < 60) return `${diffMin}m left`;
  const diffHr = Math.floor(diffMin / 60);
  return `${diffHr}h left`;
}

export function buildApprovalDecisionNotice(
  decision: ApprovalDecision,
  updated: HumanWait,
): { tone: "info" | "error"; text: string } {
  if (decision === "APPROVE") {
    if (updated.resumeDispatchStatus === "FAILED") {
      return {
        tone: "error",
        text: `Approved wait #${updated.id}, but execution resume dispatch failed. Open /approvals to retry resume.`,
      };
    }
    return {
      tone: "info",
      text: `Approved wait #${updated.id}. Execution resume queued.`,
    };
  }
  return {
    tone: "info",
    text: `Rejected wait #${updated.id}.`,
  };
}
