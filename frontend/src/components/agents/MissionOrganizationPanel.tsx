"use client";

import {
  AlertCircle,
  ArrowRight,
  Bot,
  Building2,
  CheckCircle2,
  GitBranch,
  Layers,
  ShieldAlert,
  Sparkles,
} from "lucide-react";
import { useState } from "react";

import {
  planMissionOrganization,
  provisionMissionOrganization,
} from "@/services/api";
import type {
  MissionOrganizationPlan,
  ProvisionMissionOrgResponse,
} from "@/types/missionOrg";

const CONNECTOR_OPTIONS = [
  "GITHUB",
  "GMAIL",
  "SLACK",
  "GOOGLE_DRIVE",
  "GOOGLE_SHEETS",
  "MICROSOFT_ONEDRIVE",
] as const;

interface MissionOrganizationPanelProps {
  authToken?: string;
  onProvisioned?: () => void;
}

export default function MissionOrganizationPanel({
  authToken,
  onProvisioned,
}: MissionOrganizationPanelProps) {
  const [goal, setGoal] = useState("");
  const [selectedConnectors, setSelectedConnectors] = useState<string[]>([]);
  const [includeSecurityReview, setIncludeSecurityReview] = useState(false);
  const [plan, setPlan] = useState<MissionOrganizationPlan | null>(null);
  const [provisionResult, setProvisionResult] =
    useState<ProvisionMissionOrgResponse | null>(null);
  const [planning, setPlanning] = useState(false);
  const [provisioning, setProvisioning] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const toggleConnector = (connector: string) => {
    setSelectedConnectors((prev) =>
      prev.includes(connector)
        ? prev.filter((c) => c !== connector)
        : [...prev, connector],
    );
  };

  const handlePlan = async () => {
    if (!goal.trim()) {
      setError("Enter a mission goal to synthesize an organization.");
      return;
    }
    setError(null);
    setProvisionResult(null);
    setPlanning(true);
    try {
      const next = await planMissionOrganization(
        {
          goal: goal.trim(),
          requiredConnectors: selectedConnectors,
          includeSecurityReview,
        },
        authToken,
      );
      setPlan(next);
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : "Failed to synthesize mission organization.",
      );
    } finally {
      setPlanning(false);
    }
  };

  const handleProvision = async () => {
    if (!plan) return;
    setError(null);
    setProvisioning(true);
    try {
      const res = await provisionMissionOrganization(plan, undefined, authToken);
      setProvisionResult(res);
      onProvisioned?.();
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : "Failed to provision mission agents.",
      );
    } finally {
      setProvisioning(false);
    }
  };

  const waveGroups = plan
    ? Array.from({ length: plan.parallelWaves }, (_, wave) => ({
        wave,
        tasks: plan.tasks.filter((t) => t.wave === wave),
      })).filter((g) => g.tasks.length > 0)
    : [];

  return (
    <section className="rounded-xl border border-zinc-800 bg-zinc-950/70 p-5 space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h2 className="flex items-center gap-2 text-base font-semibold text-zinc-100">
            <Sparkles className="h-4 w-4 text-indigo-400" />
            Dynamic Mission Organization
          </h2>
          <p className="mt-0.5 text-xs text-zinc-400">
            Synthesize mission-scoped departments, specialized agents, parallel
            DAG tasks, communication handoffs, and human approval checkpoints.
          </p>
        </div>
        {plan && (
          <span className="rounded-full border border-indigo-500/40 bg-indigo-500/12 px-2.5 py-0.5 text-xs font-medium text-indigo-300">
            {plan.complexity} · {plan.departments.length} depts ·{" "}
            {plan.agents.length} agents · {plan.parallelWaves} waves
          </span>
        )}
      </div>

      <div className="space-y-3">
        <textarea
          value={goal}
          onChange={(e) => setGoal(e.target.value)}
          rows={2}
          placeholder="Describe your mission (e.g. Research Q4 data in Excel, draft strategy, open GitHub PR, notify Slack, and email summary)..."
          className="w-full rounded-lg border border-zinc-800 bg-zinc-900/90 px-3 py-2 text-sm text-zinc-100 placeholder-zinc-500 focus:border-indigo-500 focus:outline-none"
        />
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-1.5">
            {CONNECTOR_OPTIONS.map((c) => {
              const active = selectedConnectors.includes(c);
              return (
                <button
                  key={c}
                  type="button"
                  onClick={() => toggleConnector(c)}
                  className={`rounded-md border px-2 py-1 text-[11px] font-medium transition-colors ${
                    active
                      ? "border-indigo-500/60 bg-indigo-500/20 text-indigo-200"
                      : "border-zinc-800 bg-zinc-900 text-zinc-400 hover:border-zinc-700 hover:text-zinc-200"
                  }`}
                >
                  {c}
                </button>
              );
            })}
            <label className="ml-2 flex items-center gap-1.5 text-xs text-zinc-400">
              <input
                type="checkbox"
                checked={includeSecurityReview}
                onChange={(e) => setIncludeSecurityReview(e.target.checked)}
                className="accent-indigo-500"
              />
              Security audit
            </label>
          </div>
          <div className="flex items-center gap-2">
            <button
              type="button"
              disabled={planning || !authToken}
              onClick={handlePlan}
              className="rounded-lg bg-indigo-600 px-3.5 py-1.5 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
            >
              {planning ? "Planning..." : "Plan Organization"}
            </button>
            {plan && (
              <button
                type="button"
                disabled={provisioning || !authToken}
                onClick={handleProvision}
                className="rounded-lg border border-emerald-500/40 bg-emerald-500/15 px-3.5 py-1.5 text-xs font-medium text-emerald-300 hover:bg-emerald-500/25 disabled:opacity-50"
              >
                {provisioning ? "Provisioning..." : "Provision Agents"}
              </button>
            )}
          </div>
        </div>
      </div>

      {error && (
        <div className="flex items-center gap-2 rounded-lg border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-300">
          <AlertCircle className="h-4 w-4 shrink-0" />
          <span>{error}</span>
        </div>
      )}

      {provisionResult && (
        <div className="flex items-center gap-2 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-300">
          <CheckCircle2 className="h-4 w-4 shrink-0" />
          <span>
            Mission {provisionResult.missionId} provisioned: created{" "}
            {provisionResult.createdAgentKeys.length}, reused{" "}
            {provisionResult.reusedAgentKeys.length} agents (memory scope:{" "}
            {provisionResult.memoryScopeKey}).
          </span>
        </div>
      )}

      {plan && (
        <div className="space-y-4 border-t border-zinc-800/80 pt-4">
          <div className="flex flex-wrap items-center gap-1.5">
            <Building2 className="h-3.5 w-3.5 text-zinc-400" />
            {plan.departments.map((d) => (
              <span
                key={d}
                className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5 text-[11px] font-medium text-zinc-300"
              >
                {d}
              </span>
            ))}
          </div>

          <div className="grid gap-3 md:grid-cols-2 lg:grid-cols-3">
            {plan.agents.map((a) => (
              <div
                key={a.agentKey}
                className="rounded-lg border border-zinc-800 bg-zinc-900/60 p-3 space-y-1.5"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="flex items-center gap-1.5 text-xs font-semibold text-zinc-100">
                    <Bot className="h-3.5 w-3.5 text-indigo-400" />
                    {a.displayName}
                  </span>
                  <span className="text-[10px] font-medium text-zinc-400">
                    {a.department}
                  </span>
                </div>
                <p className="text-[11px] text-zinc-400">{a.objective}</p>
                <div className="flex flex-wrap gap-1 pt-1">
                  {a.responsibilities.map((r) => (
                    <span
                      key={r}
                      className="rounded bg-zinc-800/80 px-1.5 py-0.5 text-[10px] text-zinc-300"
                    >
                      {r}
                    </span>
                  ))}
                </div>
              </div>
            ))}
          </div>

          <div className="space-y-2">
            <h3 className="flex items-center gap-1.5 text-xs font-semibold text-zinc-300">
              <Layers className="h-3.5 w-3.5 text-sky-400" />
              Execution Waves (Existing DAG Engine)
            </h3>
            <div className="grid gap-2 md:grid-cols-2 lg:grid-cols-4">
              {waveGroups.map((g) => (
                <div
                  key={g.wave}
                  className="rounded-lg border border-zinc-800 bg-zinc-900/40 p-2.5 space-y-1.5"
                >
                  <div className="text-[10px] font-semibold uppercase tracking-wide text-zinc-500">
                    Wave {g.wave}
                  </div>
                  {g.tasks.map((t) => (
                    <div
                      key={t.taskKey}
                      className="rounded border border-zinc-800/90 bg-zinc-950/70 p-2 text-[11px] space-y-1"
                    >
                      <div className="font-medium text-zinc-200">{t.name}</div>
                      <div className="text-[10px] text-zinc-400">
                        {t.assignedAgentKey}
                      </div>
                      {t.requiresApproval && (
                        <div className="inline-flex items-center gap-1 rounded border border-amber-500/40 bg-amber-500/12 px-1.5 py-0.5 text-[10px] text-amber-300">
                          <ShieldAlert className="h-3 w-3" />
                          HITL: {t.approvalCategory}
                        </div>
                      )}
                    </div>
                  ))}
                </div>
              ))}
            </div>
          </div>

          {plan.communicationEdges.length > 0 && (
            <div className="space-y-1.5">
              <h3 className="flex items-center gap-1.5 text-xs font-semibold text-zinc-300">
                <GitBranch className="h-3.5 w-3.5 text-emerald-400" />
                Loop-Safe Agent Handoffs (max {plan.maxCommunicationHops} hops)
              </h3>
              <div className="flex flex-wrap gap-1.5">
                {plan.communicationEdges.map((e, idx) => (
                  <span
                    key={`${e.sourceTaskKey}-${e.targetTaskKey}-${idx}`}
                    className="inline-flex items-center gap-1 rounded border border-zinc-800 bg-zinc-900/60 px-2 py-0.5 text-[10px] text-zinc-300"
                  >
                    {e.sourceTaskKey}
                    <ArrowRight className="h-3 w-3 text-zinc-500" />
                    {e.targetTaskKey} ({e.messageType})
                  </span>
                ))}
              </div>
            </div>
          )}

          <div className="rounded-lg border border-zinc-800/80 bg-zinc-900/30 p-3 text-[11px] text-zinc-400 space-y-1">
            <div className="font-semibold text-zinc-300">
              Completion Criteria
            </div>
            <ul className="list-disc pl-4 space-y-0.5">
              {plan.completionCriteria.map((c) => (
                <li key={c}>{c}</li>
              ))}
            </ul>
          </div>
        </div>
      )}
    </section>
  );
}
