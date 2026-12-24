"use client";

import {
  AlertTriangle,
  ArrowRight,
  CheckCircle2,
  GitFork,
  Radio,
  ShieldAlert,
  Users,
} from "lucide-react";

import type { WebSocketConnectionState } from "@/services/websocket";
import type {
  AgentSummaryItem,
  ConflictResolutionDecision,
  CoordinatorAssessment,
  DelegationRecord,
  PeerReviewResult,
} from "@/types/missionCoordination";

interface MissionCoordinationPanelProps {
  agents: AgentSummaryItem[];
  delegations: DelegationRecord[];
  delegationsLoading?: boolean;
  delegationsError?: string | null;
  executionId?: number | null;
  reviews: PeerReviewResult[];
  conflicts: ConflictResolutionDecision[];
  assessment: CoordinatorAssessment | null;
  wsState?: WebSocketConnectionState;
}

export default function MissionCoordinationPanel({
  agents,
  delegations,
  delegationsLoading = false,
  delegationsError = null,
  executionId = null,
  reviews,
  conflicts,
  assessment,
  wsState = "disconnected",
}: MissionCoordinationPanelProps) {
  const departments = Array.from(new Set(agents.map((a) => a.department)));

  return (
    <section
      data-testid="mission-coordination-panel"
      className="rounded-lg border border-zinc-800 bg-zinc-900/50 p-4 space-y-3"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-2 text-xs font-semibold text-zinc-200">
          <Users className="h-4 w-4 text-sky-400" />
          Organization Coordination
          {assessment && (
            <span className="rounded border border-zinc-700 bg-zinc-950 px-1.5 py-0.5 text-[10px] font-medium text-zinc-300">
              {assessment.overallStatus}
            </span>
          )}
        </div>
        <span
          className={`inline-flex items-center gap-1 rounded border px-2 py-0.5 text-[10px] ${
            wsState === "connected"
              ? "border-emerald-500/40 bg-emerald-500/10 text-emerald-300"
              : "border-zinc-700 bg-zinc-950 text-zinc-400"
          }`}
        >
          <Radio className="h-3 w-3" />
          {wsState}
        </span>
      </div>

      {departments.length > 0 && (
        <div className="flex flex-wrap gap-1.5 text-[10px]">
          {departments.map((dept) => {
            const count = agents.filter((a) => a.department === dept).length;
            return (
              <span
                key={dept}
                className="rounded border border-zinc-700 bg-zinc-950 px-2 py-0.5 text-zinc-300"
              >
                {dept} ({count})
              </span>
            );
          })}
        </div>
      )}

      {assessment && Object.keys(assessment.agentWorkload).length > 0 && (
        <div className="space-y-1">
          <div className="text-[11px] font-medium text-zinc-400">
            Agent Workload
          </div>
          <div className="flex flex-wrap gap-1.5 text-[10px]">
            {Object.entries(assessment.agentWorkload).map(([key, count]) => (
              <span
                key={key}
                className="rounded border border-sky-500/30 bg-sky-500/10 px-2 py-0.5 text-sky-300"
              >
                {key}: {count} active
              </span>
            ))}
          </div>
        </div>
      )}

      <div className="space-y-1 border-t border-zinc-800/80 pt-2">
        <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
          <GitFork className="h-3 w-3" /> Delegations ({delegations.length})
          {executionId ? (
            <span className="text-[10px] text-zinc-500">
              · exec #{executionId}
            </span>
          ) : null}
        </div>
        {delegationsLoading ? (
          <div className="text-[11px] text-zinc-500">
            Loading persisted delegations...
          </div>
        ) : delegationsError ? (
          <div className="rounded border border-red-500/30 bg-red-500/10 px-2 py-1 text-[11px] text-red-300">
            {delegationsError}
          </div>
        ) : delegations.length === 0 ? (
          <div className="text-[11px] text-zinc-500">
            {executionId
              ? "No persisted delegations for this execution yet."
              : "Select or run an execution to inspect persisted delegations."}
          </div>
        ) : (
          <ul className="max-h-32 space-y-1 overflow-y-auto text-[11px] text-zinc-300">
            {delegations.map((d) => (
              <li
                key={d.idempotencyKey}
                className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-950/60 px-2 py-1"
              >
                <span className="inline-flex items-center gap-1">
                  <span>{d.senderAgentKey}</span>
                  <ArrowRight className="h-3 w-3 text-zinc-500" />
                  <span>{d.recipientAgentKey}</span>
                  <span className="text-zinc-500">
                    ({d.messageType}, depth {d.delegationDepth}/{d.maxDelegationDepth})
                  </span>
                </span>
                <span
                  className={
                    d.accepted ? "text-emerald-400" : "text-amber-400"
                  }
                >
                  {d.accepted ? "ACCEPTED" : "REJECTED"}
                </span>
              </li>
            ))}
          </ul>
        )}
      </div>

      {reviews.length > 0 && (
        <div className="space-y-1 border-t border-zinc-800/80 pt-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <CheckCircle2 className="h-3 w-3" /> Peer Reviews ({reviews.length})
          </div>
          <ul className="space-y-1 text-[11px] text-zinc-300">
            {reviews.map((r, idx) => (
              <li
                key={`${r.taskKey}-${r.reviewerAgentKey}-${idx}`}
                className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-950/60 px-2 py-1"
              >
                <span>
                  {r.taskKey}: {r.reviewerAgentKey} → {r.authorAgentKey}
                </span>
                <span
                  className={
                    r.approved
                      ? "text-emerald-400"
                      : r.escalateToHuman
                        ? "text-red-400"
                        : "text-amber-400"
                  }
                >
                  {r.decision}
                </span>
              </li>
            ))}
          </ul>
        </div>
      )}

      {conflicts.length > 0 && (
        <div className="space-y-1 border-t border-zinc-800/80 pt-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-amber-300">
            <AlertTriangle className="h-3 w-3" /> Conflicts &amp; Escalations (
            {conflicts.length})
          </div>
          <ul className="space-y-1 text-[11px] text-zinc-300">
            {conflicts.map((c) => (
              <li
                key={c.conflictId}
                className="flex flex-wrap items-center justify-between gap-2 rounded bg-zinc-950/60 px-2 py-1"
              >
                <span>
                  {c.conflictType} ({c.severity})
                  {c.taskKey ? ` · ${c.taskKey}` : ""}
                </span>
                <span
                  className={
                    c.requiresHumanEscalation
                      ? "text-red-400"
                      : "text-amber-300"
                  }
                >
                  {c.resolutionRoute}
                </span>
              </li>
            ))}
          </ul>
        </div>
      )}

      {assessment && assessment.recommendations.length > 0 && (
        <div className="space-y-1 border-t border-zinc-800/80 pt-2">
          <div className="flex items-center gap-1.5 text-[11px] font-medium text-zinc-400">
            <ShieldAlert className="h-3 w-3" /> Coordinator Decisions (
            {assessment.recommendations.length})
          </div>
          <ul className="space-y-1 text-[11px] text-zinc-300">
            {assessment.recommendations.map((rec, idx) => (
              <li
                key={`${rec.action}-${idx}`}
                className="rounded bg-zinc-950/60 px-2 py-1"
              >
                <strong className="text-zinc-200">{rec.action}</strong>
                {rec.targetTaskKey ? ` · ${rec.targetTaskKey}` : ""} —{" "}
                {rec.rationale}
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}
