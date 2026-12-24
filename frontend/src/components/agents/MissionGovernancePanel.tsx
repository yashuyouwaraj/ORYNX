"use client";

import { History, Pause, Play, ShieldCheck, XCircle } from "lucide-react";

import type {
  MissionAuditEntry,
  MissionStateResponse,
  PlanVersionSnapshot,
} from "@/types/missionLifecycle";

interface MissionGovernancePanelProps {
  state: MissionStateResponse | null;
  versions: PlanVersionSnapshot[];
  audit: MissionAuditEntry[];
  onPause?: () => void;
  onResume?: () => void;
  onCancel?: () => void;
  onApprove?: (version: number, planHash: string) => void;
}

export default function MissionGovernancePanel({
  state,
  versions,
  audit,
  onPause,
  onResume,
  onCancel,
  onApprove,
}: MissionGovernancePanelProps) {
  if (!state) return null;

  const canPause = state.allowedTransitions.includes("PAUSED");
  const canResume =
    state.state === "PAUSED" && state.allowedTransitions.includes("RUNNING");
  const canCancel = state.allowedTransitions.includes("CANCELLED");
  const canApprove =
    state.state === "AWAITING_APPROVAL" || state.state === "PLANNED";
  const latestVersion = versions[versions.length - 1];

  return (
    <section className="rounded-lg border border-zinc-800 bg-zinc-900/50 p-4 space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2 text-xs font-semibold text-zinc-200">
          <ShieldCheck className="h-4 w-4 text-emerald-400" />
          Governance: {state.state} · v{state.currentPlanVersion}
          {state.executingPlanVersion !== null
            ? ` (exec v${state.executingPlanVersion})`
            : ""}
          <span className="text-[10px] font-normal text-zinc-500">
            gen {state.generation}
          </span>
        </div>
        <div className="flex flex-wrap items-center gap-1.5">
          {canApprove && latestVersion && onApprove && (
            <button
              type="button"
              onClick={() =>
                onApprove(latestVersion.version, latestVersion.planHash)
              }
              className="rounded border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-1 text-[11px] font-medium text-emerald-300 hover:bg-emerald-500/25"
            >
              Approve v{latestVersion.version}
            </button>
          )}
          <button
            type="button"
            disabled={!canPause || !onPause}
            onClick={onPause}
            className="inline-flex items-center gap-1 rounded border border-zinc-700 bg-zinc-900 px-2.5 py-1 text-[11px] text-zinc-200 disabled:opacity-40"
          >
            <Pause className="h-3 w-3" /> Pause
          </button>
          <button
            type="button"
            disabled={!canResume || !onResume}
            onClick={onResume}
            className="inline-flex items-center gap-1 rounded border border-zinc-700 bg-zinc-900 px-2.5 py-1 text-[11px] text-zinc-200 disabled:opacity-40"
          >
            <Play className="h-3 w-3" /> Resume
          </button>
          <button
            type="button"
            disabled={!canCancel || !onCancel}
            onClick={onCancel}
            className="inline-flex items-center gap-1 rounded border border-red-500/40 bg-red-500/10 px-2.5 py-1 text-[11px] text-red-300 disabled:opacity-40"
          >
            <XCircle className="h-3 w-3" /> Cancel
          </button>
        </div>
      </div>

      {versions.length > 0 && (
        <div className="flex flex-wrap gap-1.5 text-[10px]">
          {versions.map((v) => (
            <span
              key={v.version}
              className={`rounded border px-2 py-0.5 ${
                v.approved
                  ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
                  : "border-zinc-700 bg-zinc-950 text-zinc-400"
              }`}
            >
              v{v.version} {v.approved ? "Approved" : "Unapproved"}
              {v.rolledBack ? ` (rollback v${v.sourceVersion})` : ""}
            </span>
          ))}
        </div>
      )}

      {audit.length > 0 && (
        <div className="space-y-1 border-t border-zinc-800/80 pt-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <History className="h-3 w-3" /> Audit Timeline ({audit.length})
          </div>
          <ul className="max-h-36 space-y-1 overflow-y-auto text-[11px] text-zinc-400">
            {audit.map((entry) => (
              <li
                key={entry.eventId}
                className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-950/60 px-2 py-1"
              >
                <span>
                  <strong className="text-zinc-200">{entry.eventType}</strong>{" "}
                  · v{entry.planVersion} · {entry.reason}
                </span>
                <span className="text-[10px] text-zinc-500">{entry.actor}</span>
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}
