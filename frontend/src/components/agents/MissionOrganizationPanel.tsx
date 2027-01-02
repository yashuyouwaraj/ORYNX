"use client";

import Link from "next/link";
import {
  AlertCircle,
  ArrowRight,
  Bot,
  Building2,
  CheckCircle2,
  GitBranch,
  Layers,
  Radio,
  ShieldAlert,
  Sparkles,
  Workflow,
} from "lucide-react";
import { useEffect, useState } from "react";

import {
  assessMissionCoordination,
  assessMissionIntelligence,
  getMyOrganizations,
  listMissionDelegations,
  materializeMissionWorkflow,
  planMissionOrganization,
  proposeAdaptiveMissionPlan,
  provisionMissionOrganization,
} from "@/services/api";
import type { MyEnterpriseOrg } from "@/types/enterprise";
import MissionCoordinationPanel from "@/components/agents/MissionCoordinationPanel";
import MissionIntelligencePanel from "@/components/agents/MissionIntelligencePanel";
import type {
  CoordinatorAssessment,
  DelegationRecord,
} from "@/types/missionCoordination";
import type {
  MissionIntelligenceAssessResponse,
  ProposedAdaptivePlanResponse,
} from "@/types/missionIntelligence";
import {
  connectWebSocket,
  type WebSocketConnectionState,
} from "@/services/websocket";
import type {
  MaterializeMissionResponse,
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

type LiveTaskStatus =
  | "PLANNED"
  | "PENDING"
  | "QUEUED"
  | "RUNNING"
  | "COMPLETED"
  | "FAILED"
  | "APPROVAL_REQUIRED";

function taskStatusBadgeClass(status: LiveTaskStatus): string {
  switch (status) {
    case "COMPLETED":
      return "border-emerald-500/40 bg-emerald-500/12 text-emerald-300";
    case "RUNNING":
      return "border-sky-500/40 bg-sky-500/12 text-sky-300";
    case "FAILED":
      return "border-red-500/40 bg-red-500/12 text-red-300";
    case "APPROVAL_REQUIRED":
      return "border-amber-500/40 bg-amber-500/12 text-amber-300";
    case "QUEUED":
    case "PENDING":
      return "border-indigo-500/40 bg-indigo-500/12 text-indigo-300";
    default:
      return "border-zinc-700 bg-zinc-900 text-zinc-400";
  }
}

function normalizeLiveStatus(raw?: string): LiveTaskStatus {
  const upper = (raw ?? "").toUpperCase();
  if (upper.includes("APPROV") || upper.includes("WAIT")) return "APPROVAL_REQUIRED";
  if (upper === "COMPLETED" || upper === "SUCCESS") return "COMPLETED";
  if (upper === "RUNNING" || upper === "IN_PROGRESS") return "RUNNING";
  if (upper === "FAILED" || upper === "ERROR" || upper === "REJECTED") return "FAILED";
  if (upper === "PENDING" || upper === "QUEUED") return "QUEUED";
  return "PLANNED";
}

interface MissionOrganizationPanelProps {
  authToken?: string;
  selectedExecutionId?: number | null;
  onProvisioned?: () => void;
}

export default function MissionOrganizationPanel({
  authToken,
  selectedExecutionId = null,
  onProvisioned,
}: MissionOrganizationPanelProps) {
  const [goal, setGoal] = useState("");
  const [selectedConnectors, setSelectedConnectors] = useState<string[]>([]);
  const [includeSecurityReview, setIncludeSecurityReview] = useState(false);
  const [useAiPlanner, setUseAiPlanner] = useState(true);
  const [selectedOrgKey, setSelectedOrgKey] = useState("");
  const [myOrgs, setMyOrgs] = useState<MyEnterpriseOrg[]>([]);
  const [plan, setPlan] = useState<MissionOrganizationPlan | null>(null);

  useEffect(() => {
    let cancelled = false;
    if (!authToken) {
      void Promise.resolve().then(() => {
        if (!cancelled) setMyOrgs([]);
      });
      return () => {
        cancelled = true;
      };
    }
    getMyOrganizations(authToken)
      .then((orgs) => {
        if (cancelled) return;
        setMyOrgs(orgs);
        const active = orgs.filter((o) => o.status === "ACTIVE");
        if (active.length === 1) {
          setSelectedOrgKey((prev) => prev || active[0].orgKey);
        }
      })
      .catch(() => {
        if (!cancelled) setMyOrgs([]);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken]);
  const [provisionResult, setProvisionResult] =
    useState<ProvisionMissionOrgResponse | null>(null);
  const [materialized, setMaterialized] =
    useState<MaterializeMissionResponse | null>(null);
  const [planning, setPlanning] = useState(false);
  const [provisioning, setProvisioning] = useState(false);
  const [materializing, setMaterializing] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const [wsState, setWsState] = useState<WebSocketConnectionState>("disconnected");
  const [liveWorkflowStatus, setLiveWorkflowStatus] = useState<string | null>(null);
  const [liveTaskStatuses, setLiveTaskStatuses] = useState<
    Record<string, { status: LiveTaskStatus; message?: string }>
  >({});
  const [assessment, setAssessment] = useState<CoordinatorAssessment | null>(null);
  const [liveExecutionId, setLiveExecutionId] = useState<number | null>(null);
  const [delegations, setDelegations] = useState<DelegationRecord[]>([]);
  const [delegationsLoading, setDelegationsLoading] = useState(false);
  const [delegationsError, setDelegationsError] = useState<string | null>(null);
  const [delegationRefreshSeq, setDelegationRefreshSeq] = useState(0);
  const [intelAssessment, setIntelAssessment] =
    useState<MissionIntelligenceAssessResponse | null>(null);
  const [intelProposal, setIntelProposal] =
    useState<ProposedAdaptivePlanResponse | null>(null);
  const [intelLoading, setIntelLoading] = useState(false);
  const [intelError, setIntelError] = useState<string | null>(null);
  const [intelProposing, setIntelProposing] = useState(false);

  const activeExecutionId = selectedExecutionId ?? liveExecutionId;

  useEffect(() => {
    let cancelled = false;
    if (!plan || !authToken) {
      void Promise.resolve().then(() => {
        if (cancelled) return;
        setIntelAssessment(null);
        setIntelProposal(null);
        setIntelError(null);
        setIntelLoading(false);
      });
      return () => {
        cancelled = true;
      };
    }
    const taskStatuses: Record<string, string> = {};
    for (const [k, v] of Object.entries(liveTaskStatuses)) {
      taskStatuses[k] = v.status;
    }
    void Promise.resolve().then(() => {
      if (cancelled) return;
      setIntelLoading(true);
      setIntelError(null);
      return assessMissionIntelligence(plan.missionId, { taskStatuses }, authToken)
        .then((res) => {
          if (!cancelled) setIntelAssessment(res);
        })
        .catch((err) => {
          if (!cancelled) {
            setIntelAssessment(null);
            setIntelError(
              err instanceof Error
                ? err.message
                : "Failed to load mission intelligence assessment.",
            );
          }
        })
        .finally(() => {
          if (!cancelled) setIntelLoading(false);
        });
    });
    return () => {
      cancelled = true;
    };
  }, [authToken, plan, liveTaskStatuses, delegationRefreshSeq]);

  const handleProposeRevision = async () => {
    if (!plan || !authToken) return;
    const completedTaskKeys = Object.entries(liveTaskStatuses)
      .filter(([, v]) => v.status === "COMPLETED")
      .map(([k]) => k);
    const runningTaskKeys = Object.entries(liveTaskStatuses)
      .filter(([, v]) => v.status === "RUNNING")
      .map(([k]) => k);
    setIntelProposing(true);
    setIntelError(null);
    try {
      const proposal = await proposeAdaptiveMissionPlan(
        plan.missionId,
        {
          reason: "Human-reviewed adaptive plan proposal",
          completedTaskKeys,
          runningTaskKeys,
          useAiPlanner,
        },
        authToken,
      );
      setIntelProposal(proposal);
    } catch (err) {
      setIntelError(
        err instanceof Error
          ? err.message
          : "Failed to generate adaptive plan proposal.",
      );
    } finally {
      setIntelProposing(false);
    }
  };

  useEffect(() => {
    const workflowId = materialized?.workflowId;
    let cancelled = false;
    if (!plan || !workflowId || !activeExecutionId || !authToken) {
      void Promise.resolve().then(() => {
        if (cancelled) return;
        setDelegations([]);
        setDelegationsError(null);
        setDelegationsLoading(false);
      });
      return () => {
        cancelled = true;
      };
    }
    void Promise.resolve().then(() => {
      if (cancelled) return;
      setDelegationsLoading(true);
      setDelegationsError(null);
      return listMissionDelegations(plan.missionId, workflowId, activeExecutionId, authToken)
        .then((records) => {
          if (!cancelled) {
            setDelegations(Array.isArray(records) ? records : []);
          }
        })
        .catch((err) => {
          if (!cancelled) {
            setDelegations([]);
            setDelegationsError(
              err instanceof Error
                ? err.message
                : "Failed to load persisted delegations.",
            );
          }
        })
        .finally(() => {
          if (!cancelled) setDelegationsLoading(false);
        });
    });
    return () => {
      cancelled = true;
    };
  }, [authToken, plan, materialized?.workflowId, activeExecutionId, delegationRefreshSeq]);

  useEffect(() => {
    let cancelled = false;
    if (!plan || !authToken) {
      void Promise.resolve().then(() => {
        if (!cancelled) setAssessment(null);
      });
      return () => {
        cancelled = true;
      };
    }
    const taskStatuses: Record<string, string> = {};
    for (const [k, v] of Object.entries(liveTaskStatuses)) {
      taskStatuses[k] = v.status;
    }
    assessMissionCoordination(plan.missionId, { plan, taskStatuses }, authToken)
      .then((res) => {
        if (!cancelled) setAssessment(res);
      })
      .catch(() => {
        if (!cancelled) setAssessment(null);
      });
    return () => {
      cancelled = true;
    };
  }, [authToken, plan, liveTaskStatuses]);

  useEffect(() => {
    const workflowId = materialized?.workflowId;
    if (!workflowId || !authToken) {
      return;
    }

    const disconnect = connectWebSocket(
      (wfEvent) => {
        if (wfEvent.workflowId === workflowId && wfEvent.status) {
          setLiveWorkflowStatus(String(wfEvent.status));
          const execId = (wfEvent as { executionId?: number }).executionId;
          if (typeof execId === "number" && execId > 0) {
            setLiveExecutionId(execId);
            setDelegationRefreshSeq((s) => s + 1);
          }
        }
      },
      (taskEvent) => {
        if (taskEvent.workflowId !== workflowId) return;
        const execId = (taskEvent as { executionId?: number }).executionId;
        if (typeof execId === "number" && execId > 0) {
          setLiveExecutionId(execId);
          setDelegationRefreshSeq((s) => s + 1);
        }
        const key =
          (taskEvent as { taskKey?: string }).taskKey ?? taskEvent.taskName;
        if (!key) return;
        const nextStatus = normalizeLiveStatus(taskEvent.status);
        setLiveTaskStatuses((prev) => ({
          ...prev,
          [key]: { status: nextStatus },
        }));
      },
      {
        token: authToken,
        workflowId,
        onConnectionStateChange: setWsState,
      },
    );

    return () => {
      disconnect();
    };
  }, [authToken, materialized?.workflowId]);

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
    setMaterialized(null);
    setLiveWorkflowStatus(null);
    setLiveTaskStatuses({});
    setPlanning(true);
    try {
      const next = await planMissionOrganization(
        {
          goal: goal.trim(),
          requiredConnectors: selectedConnectors,
          includeSecurityReview,
          useAiPlanner,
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

  const handleMaterialize = async () => {
    if (!plan) return;
    const activeOrgs = myOrgs.filter((o) => o.status === "ACTIVE");
    if (activeOrgs.length > 1 && !selectedOrgKey) {
      setError("Select an organization before creating an executable mission workflow.");
      return;
    }
    setError(null);
    setMaterializing(true);
    try {
      const res = await materializeMissionWorkflow(plan, authToken, selectedOrgKey || undefined);
      setMaterialized(res);
      onProvisioned?.();
    } catch (err) {
      setError(
        err instanceof Error
          ? err.message
          : "Failed to create executable mission workflow.",
      );
    } finally {
      setMaterializing(false);
    }
  };

  const plannerSource =
    typeof plan?.observability?.plannerSource === "string"
      ? plan.observability.plannerSource
      : "DETERMINISTIC";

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
            Synthesize AI-assisted mission organizations, provision tenant-scoped
            agents, materialize executable DAG workflows, and observe live
            execution state.
          </p>
        </div>
        {plan && (
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="rounded-full border border-indigo-500/40 bg-indigo-500/12 px-2.5 py-0.5 text-xs font-medium text-indigo-300">
              {plan.complexity} · {plan.departments.length} depts ·{" "}
              {plan.agents.length} agents · {plan.parallelWaves} waves
            </span>
            <span className="rounded-full border border-zinc-700 bg-zinc-900 px-2.5 py-0.5 text-[11px] font-medium text-zinc-300">
              {plannerSource}
            </span>
          </div>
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
                checked={useAiPlanner}
                onChange={(e) => setUseAiPlanner(e.target.checked)}
                className="accent-indigo-500"
              />
              AI Planner
            </label>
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
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              disabled={planning || !authToken}
              onClick={handlePlan}
              className="rounded-lg bg-indigo-600 px-3.5 py-1.5 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
            >
              {planning ? "Planning..." : "Plan Organization"}
            </button>
            {plan && (
              <>
                {myOrgs.length > 0 && (
                  <select
                    aria-label="Mission Organization"
                    value={selectedOrgKey}
                    onChange={(e) => setSelectedOrgKey(e.target.value)}
                    className="rounded-lg border border-zinc-700 bg-zinc-950 px-2.5 py-1.5 text-xs text-zinc-200 focus:border-sky-500 focus:outline-none"
                  >
                    <option value="">Select org...</option>
                    {myOrgs.map((org) => (
                      <option
                        key={org.orgKey}
                        value={org.orgKey}
                        disabled={org.status !== "ACTIVE"}
                      >
                        {org.displayName} ({org.orgKey})
                        {org.status !== "ACTIVE" ? " — SUSPENDED" : ""}
                      </option>
                    ))}
                  </select>
                )}
                <button
                  type="button"
                  disabled={provisioning || !authToken}
                  onClick={handleProvision}
                  className="rounded-lg border border-emerald-500/40 bg-emerald-500/15 px-3.5 py-1.5 text-xs font-medium text-emerald-300 hover:bg-emerald-500/25 disabled:opacity-50"
                >
                  {provisioning ? "Provisioning..." : "Provision Agents"}
                </button>
                <button
                  type="button"
                  disabled={materializing || !authToken}
                  onClick={handleMaterialize}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-sky-500/40 bg-sky-500/15 px-3.5 py-1.5 text-xs font-medium text-sky-300 hover:bg-sky-500/25 disabled:opacity-50"
                >
                  <Workflow className="h-3.5 w-3.5" />
                  {materializing
                    ? "Creating..."
                    : "Create Executable Workflow"}
                </button>
              </>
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

      {materialized && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-sky-500/40 bg-sky-500/10 px-3 py-2 text-xs text-sky-200">
          <span className="flex items-center gap-2">
            <Radio className="h-3.5 w-3.5" />
            Workflow #{materialized.workflowId} created ({materialized.taskCount}{" "}
            tasks · WS: {wsState}
            {liveWorkflowStatus ? ` · Status: ${liveWorkflowStatus}` : ""})
          </span>
          <Link
            href={`/workflows/${materialized.workflowId}`}
            className="font-medium text-sky-300 underline hover:text-sky-100"
          >
            Open Workflow
          </Link>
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
                  {g.tasks.map((t) => {
                    const live =
                      liveTaskStatuses[t.taskKey] ?? liveTaskStatuses[t.name];
                    const status: LiveTaskStatus = live?.status ?? "PLANNED";
                    return (
                      <div
                        key={t.taskKey}
                        className="rounded border border-zinc-800/90 bg-zinc-950/70 p-2 text-[11px] space-y-1"
                      >
                        <div className="flex items-start justify-between gap-1">
                          <span className="font-medium text-zinc-200">
                            {t.name}
                          </span>
                          <span
                            className={`shrink-0 rounded border px-1.5 py-0.5 text-[9px] font-semibold ${taskStatusBadgeClass(status)}`}
                          >
                            {status}
                          </span>
                        </div>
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
                    );
                  })}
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

          <MissionCoordinationPanel
            agents={plan.agents.map((a) => ({
              agentKey: a.agentKey,
              role: a.role,
              department: a.department,
              status: a.status,
            }))}
            delegations={delegations}
            delegationsLoading={delegationsLoading}
            delegationsError={delegationsError}
            executionId={activeExecutionId}
            reviews={[]}
            conflicts={[]}
            assessment={assessment}
            wsState={wsState}
          />

          <MissionIntelligencePanel
            assessment={intelAssessment}
            proposal={intelProposal}
            loading={intelLoading}
            error={intelError}
            proposing={intelProposing}
            onProposeRevision={handleProposeRevision}
          />
        </div>
      )}
    </section>
  );
}
