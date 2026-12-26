"use client";

import { Brain, ShieldAlert, Sparkles } from "lucide-react";

import type {
  MissionIntelligenceAssessResponse,
  ProposedAdaptivePlanResponse,
} from "@/types/missionIntelligence";

interface MissionIntelligencePanelProps {
  assessment: MissionIntelligenceAssessResponse | null;
  proposal?: ProposedAdaptivePlanResponse | null;
  loading?: boolean;
  error?: string | null;
  proposing?: boolean;
  onProposeRevision?: () => void;
}

export default function MissionIntelligencePanel({
  assessment,
  proposal = null,
  loading = false,
  error = null,
  proposing = false,
  onProposeRevision,
}: MissionIntelligencePanelProps) {
  return (
    <section
      data-testid="mission-intelligence-panel"
      className="rounded-lg border border-zinc-800 bg-zinc-900/50 p-4 space-y-3"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2 text-xs font-semibold text-zinc-200">
          <Brain className="h-4 w-4 text-violet-400" />
          Mission Intelligence
          {assessment && (
            <span className="rounded border border-zinc-700 bg-zinc-950 px-1.5 py-0.5 text-[10px] font-medium text-zinc-300">
              {assessment.healthStatus} · v{assessment.context.planVersion}
            </span>
          )}
        </div>
        <div className="flex flex-wrap items-center gap-1.5">
          {assessment && (
            <span className="rounded border border-violet-500/30 bg-violet-500/10 px-2 py-0.5 text-[10px] font-medium text-violet-300">
              {assessment.stage}
            </span>
          )}
          {assessment && onProposeRevision && (
            <button
              type="button"
              disabled={proposing}
              onClick={onProposeRevision}
              className="rounded border border-indigo-500/40 bg-indigo-500/15 px-2 py-0.5 text-[10px] font-medium text-indigo-200 hover:bg-indigo-500/25 disabled:opacity-50"
            >
              {proposing ? "Proposing..." : "Propose Revision"}
            </button>
          )}
        </div>
      </div>

      {loading ? (
        <div className="text-[11px] text-zinc-500">
          Evaluating mission intelligence context...
        </div>
      ) : error ? (
        <div className="rounded border border-red-500/30 bg-red-500/10 px-2 py-1 text-[11px] text-red-300">
          {error}
        </div>
      ) : !assessment ? (
        <div className="text-[11px] text-zinc-500">
          No intelligence assessment available for this mission yet.
        </div>
      ) : (
        <div className="space-y-2">
          <div className="flex flex-wrap gap-1.5 text-[10px] text-zinc-300">
            <span className="rounded border border-emerald-500/30 bg-emerald-500/10 px-2 py-0.5 text-emerald-300">
              {assessment.context.completedTasks.length} completed
            </span>
            <span className="rounded border border-sky-500/30 bg-sky-500/10 px-2 py-0.5 text-sky-300">
              {assessment.context.runningTasks.length} running
            </span>
            <span className="rounded border border-amber-500/30 bg-amber-500/10 px-2 py-0.5 text-amber-300">
              {assessment.context.blockedTasks.length} blocked
            </span>
            <span className="rounded border border-red-500/30 bg-red-500/10 px-2 py-0.5 text-red-300">
              {assessment.context.failedTasks.length} failed
            </span>
          </div>

          {assessment.recommendations.length > 0 && (
            <div className="space-y-1 border-t border-zinc-800/80 pt-2">
              <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
                <Sparkles className="h-3 w-3" /> Recommendations (
                {assessment.recommendations.length})
              </div>
              <ul className="space-y-1 text-[11px] text-zinc-300">
                {assessment.recommendations.map((rec) => (
                  <li
                    key={rec.id}
                    className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-950/60 px-2 py-1"
                  >
                    <span>
                      <strong className="text-zinc-100">{rec.action}</strong> —{" "}
                      {rec.reason}
                    </span>
                    <span className="inline-flex items-center gap-1 text-[10px]">
                      {rec.requiresApproval && (
                        <span className="inline-flex items-center gap-0.5 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-amber-300">
                          <ShieldAlert className="h-2.5 w-2.5" /> Approval
                        </span>
                      )}
                      <span className="text-zinc-500">{rec.riskLevel}</span>
                    </span>
                  </li>
                ))}
              </ul>
            </div>
          )}

          {proposal && (
            <div className="rounded border border-indigo-500/30 bg-indigo-500/10 px-2.5 py-1.5 text-[11px] text-indigo-200">
              <strong>{proposal.stage}</strong> · {proposal.proposalId} (base v
              {proposal.basePlanVersion} · {proposal.plannerSource})
              {proposal.validationPassed
                ? " — Validated DAG ready for governed approval"
                : ` — Invalid: ${proposal.validationErrors.join("; ")}`}
            </div>
          )}
        </div>
      )}
    </section>
  );
}
